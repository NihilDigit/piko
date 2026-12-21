package dev.piko.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FastRewind
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.LinearScale
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.SubToSubAlignmentUiState
import dev.piko.shared.media.player.VadAlignmentUiState
import dev.piko.shared.media.player.formatSubtitleDelayDisplay
import dev.piko.shared.media.subtitle.AlignmentCandidate
import dev.piko.shared.media.subtitle.ReferenceSubtitleOption
import dev.piko.shared.media.subtitle.SubtitleCalibrationMath
import dev.piko.shared.media.subtitle.SubtitleCalibrationSession
import dev.piko.shared.media.subtitle.SubtitleCueIndex
import dev.piko.shared.media.subtitle.SubtitleCueItem
import dev.piko.shared.media.subtitle.SubtitleRatePhenomenon
import dev.piko.shared.media.subtitle.SubtitleRatePreset
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.theme.tabular

internal enum class CalibrationToolbarMode {
    None,
    CuePicker,
    TwoPointSecondAnchor,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleCalibrationPanel(
    session: SubtitleCalibrationSession?,
    isLandscape: Boolean,
    playheadMillisProvider: () -> Long,
    capturedPlayheadMs: Long? = null,
    cues: List<SubtitleCueItem>,
    isLoadingCues: Boolean,
    referenceOptions: List<ReferenceSubtitleOption>,
    subToSubState: SubToSubAlignmentUiState,
    vadState: VadAlignmentUiState,
    onLoadCues: () -> Unit,
    onRewind5s: () -> Unit,
    onAlignToCue: (SubtitleCueItem) -> Unit,
    onAddAnchor: () -> Unit,
    onRemoveAnchor: (Int) -> Unit,
    onApplyRatePreset: (SubtitleRatePreset) -> Unit,
    onRunSubToSub: (ReferenceSubtitleOption) -> Unit,
    onRunVad: (Boolean) -> Unit,
    onCancelVad: () -> Unit,
    onApplyCandidate: (AlignmentCandidate) -> Unit,
    onResetToOriginal: () -> Unit,
    onEnterToolbarMode: (CalibrationToolbarMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var cueQuery by remember { mutableStateOf("") }
    var expandedPhenomenon by remember { mutableStateOf<SubtitleRatePhenomenon?>(null) }

    LaunchedEffect(session?.subtitleKey) {
        onLoadCues()
    }

    val bucketedPlayheadMs by remember(capturedPlayheadMs, playheadMillisProvider) {
        derivedStateOf {
            capturedPlayheadMs ?: ((playheadMillisProvider() / 500L) * 500L)
        }
    }
    val visibleCues = if (cueQuery.isNotBlank()) {
        remember(cues, cueQuery) {
            SubtitleCueIndex.searchCues(cues, cueQuery, maxCount = 30)
        }
    } else {
        val anchorPlayheadMs = bucketedPlayheadMs
        remember(cues, anchorPlayheadMs, session?.scaleA, session?.effectiveOffsetB) {
            SubtitleCueIndex.nearbyCues(
                cues = cues,
                videoPosMs = anchorPlayheadMs,
                scaleA = session?.scaleA ?: 1.0,
                offsetB = session?.effectiveOffsetB ?: 0L,
                maxCount = 24,
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // 1. 当前参数摘要
        if (session != null) {
            val offsetLabel = when {
                session.effectiveOffsetB == 0L -> "0.0 s"
                else -> formatSubtitleDelayDisplay(session.effectiveOffsetB)
            }
            val rateDesc = SubtitleCalibrationMath.describeRateRatio(session.scaleA)
            Surface(
                shape = ListItemDefaults.segmentedShapes(index = 0, count = 1).shape,
                color = colors.surfaceContainer,
                contentColor = colors.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = tr(
                            "当前偏移：$offsetLabel / $rateDesc",
                            "Current offset: $offsetLabel / $rateDesc",
                            "現在の補正：$offsetLabel / $rateDesc",
                            "현재 보정: $offsetLabel / $rateDesc",
                            "目前偏移：$offsetLabel / $rateDesc",
                        ),
                        style = MaterialTheme.typography.bodyMedium.tabular,
                        fontWeight = FontWeight.Medium,
                        color = if (session.isCalibrated) colors.primary else colors.onSurface,
                    )
                    Text(
                        text = tr(
                            "已打锚点：${session.anchors.size} 个",
                            "Anchors: ${session.anchors.size}",
                            "基準点：${session.anchors.size} 個",
                            "기준점: ${session.anchors.size}개",
                            "已打錨點：${session.anchors.size} 個",
                        ),
                        style = MaterialTheme.typography.bodySmall.tabular,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }

        // 2. 参考字幕对齐（仅在确实存在可用参照时高亮置顶）
        if (referenceOptions.isNotEmpty()) {
            PlayerPanelSection(tr("参考字幕对齐", "Align with reference", "参照字幕で自動同期", "참조 자막으로 자동 정렬", "參考字幕對齊")) {
                Column(verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
                    referenceOptions.forEachIndexed { idx, option ->
                        val shape = ListItemDefaults.segmentedShapes(index = idx, count = referenceOptions.size).shape
                        val isRunningThis = subToSubState.isRunning && subToSubState.referenceLabel == option.displayLabel
                        Surface(
                            shape = shape,
                            color = colors.secondaryContainer.copy(alpha = 0.72f),
                            contentColor = colors.onSecondaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .handCursor()
                                .let { mod ->
                                    if (!subToSubState.isRunning) {
                                        mod.clickableSafe { onRunSubToSub(option) }
                                    } else {
                                        mod
                                    }
                                },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = option.displayLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (option.lowConfidenceSource) {
                                            tr("在线参考（需确认预览）", "Online reference (preview confirm)", "オンライン参照（要確認）", "온라인 참조 (미리보기 확인)", "線上參考（需確認預覽）")
                                        } else {
                                            tr("零视频流量，1 秒内自动对齐", "Zero video traffic, aligns under 1 s", "動画通信なし、1秒以内で自動同期", "동영상 트래픽 없이 1초 이내 자동 정렬", "零影片流量，1 秒內自動對齊")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSecondaryContainer.copy(alpha = 0.8f),
                                    )
                                }
                                if (isRunningThis) {
                                    CompactProgressIndicator(modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    if (subToSubState.candidates.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        AlignmentCandidateRow(
                            candidates = subToSubState.candidates,
                            onApply = onApplyCandidate,
                        )
                    }
                    subToSubState.errorMessage?.let { err ->
                        Spacer(Modifier.height(4.dp))
                        Text(text = err, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                }
            }
        }

        // 3. 按句对齐
        PlayerPanelSection(
            title = tr("按句对齐", "Align by cue", "セリフ合わせ", "대사로 맞추기", "按句對齊"),
            supportingText = tr(
                "听到某句台词刚出口时，点击下方对应台词即可一键对准",
                "Tap the matching line right as you hear it start speaking",
                "セリフが聞こえた瞬間に下の該当行をタップすると即座に合います",
                "대사가 들리기 시작하는 순간 아래 해당 대사를 눌러 바로 맞추세요",
                "聽到某句台詞剛出口時，點擊下方對應台詞即可一鍵對準",
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = onRewind5s,
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.handCursor(),
                    ) {
                        Icon(Icons.Outlined.FastRewind, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("回退 5 秒重听", "Rewind 5s", "5秒戻る", "5초 되감기", "倒退 5 秒重聽"), style = MaterialTheme.typography.labelMedium)
                    }
                    if (!isLandscape) {
                        OutlinedButton(
                            onClick = { onEnterToolbarMode(CalibrationToolbarMode.CuePicker) },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.handCursor(),
                        ) {
                            Text(tr("边看边选", "Overlay bar", "画面上で選択", "화면에서 선택", "邊看邊選"), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                OutlinedTextField(
                    value = cueQuery,
                    onValueChange = { cueQuery = it },
                    singleLine = true,
                    placeholder = { Text(tr("搜索台词关键词…", "Filter dialogue…", "セリフを検索…", "대사 검색…", "搜尋台詞關鍵詞…")) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = if (cueQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { cueQuery = "" }, modifier = Modifier.handCursor()) {
                                Icon(Icons.Filled.Close, contentDescription = tr("清空", "Clear", "クリア", "지우기", "清空"))
                            }
                        }
                    } else null,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isLoadingCues) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(vertical = 8.dp),
                    ) {
                        CompactProgressIndicator(modifier = Modifier.size(16.dp))
                        Text(tr("正在解析对白…", "Parsing cues…", "字幕を解析中…", "자막 분석 중…", "正在解析對白…"), style = MaterialTheme.typography.bodySmall)
                    }
                } else if (visibleCues.isEmpty()) {
                    Text(
                        text = tr("未找到匹配台词", "No matching cues", "一致するセリフがありません", "일치하는 대사가 없습니다", "找不到相符台詞"),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
                        visibleCues.take(8).forEachIndexed { idx, cue ->
                            val count = minOf(8, visibleCues.size)
                            val shape = ListItemDefaults.segmentedShapes(index = idx, count = count).shape
                            Surface(
                                shape = shape,
                                color = colors.surfaceContainer,
                                contentColor = colors.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .clickableSafe { onAlignToCue(cue) }
                                    .handCursor(),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = formatTime(cue.startMs),
                                        style = MaterialTheme.typography.labelSmall.tabular,
                                        color = colors.primary,
                                    )
                                    Text(
                                        text = cue.plainText,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. 双点 / 多点锚点校准
        val anchors = session?.anchors.orEmpty()
        val anchorGuideText = when (anchors.size) {
            0 -> tr(
                "第 1 步：先在片头把字幕调准，再点击下方记录锚点 1",
                "Step 1: Align subtitles near the start, then tap below to record Anchor 1",
                "手順 1：冒頭で字幕を合わせてから下を押して基準点 1 を記録します",
                "1단계: 초반에서 자막을 맞춘 뒤 아래를 눌러 기준점 1을 기록하세요",
                "第 1 步：先在片頭把字幕調準，再點擊下方記錄錨點 1",
            )
            1 -> tr(
                "第 2 步：拖到至少 1 分钟后的片尾再次调准字幕，再点击记录锚点 2",
                "Step 2: Seek at least 1 min later, re-align subtitles, then tap to record Anchor 2",
                "手順 2：1 分以上先の終盤へ移動して再び字幕を合わせ、基準点 2 を記録します",
                "2단계: 최소 1분 이상 뒤 후반으로 이동해 자막을 다시 맞춘 뒤 기준점 2를 기록하세요",
                "第 2 步：拖到至少 1 分鐘後的片尾再次調準字幕，再點擊記錄錨點 2",
            )
            else -> tr(
                "已完成漂移校准；如需更准，可在中段调准后继续追加锚点",
                "Drift calibration active; re-align mid-video and add more anchors to refine",
                "ドリフト校正済みです。中盤で合わせて基準点を追加するとさらに高精度になります",
                "드리프트 보정이 적용되었습니다. 중반에서 다시 맞춰 기준점을 추가해 정밀도를 높일 수 있습니다",
                "已完成漂移校準；如需更準，可在中段調準後繼續追加錨點",
            )
        }
        PlayerPanelSection(
            title = tr("双点校准（解决越看越偏）", "Two-point drift calibration", "2点ドリフト校正", "2점 드리프트 보정", "雙點校準（解決越看越偏）"),
            supportingText = anchorGuideText,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (anchors.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
                        anchors.forEachIndexed { idx, anchor ->
                            val shape = ListItemDefaults.segmentedShapes(index = idx, count = anchors.size).shape
                            Surface(
                                shape = shape,
                                color = colors.surfaceContainer,
                                contentColor = colors.onSurface,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(Icons.Outlined.LinearScale, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.primary)
                                    Text(
                                        text = tr(
                                            "锚点 ${idx + 1}：字幕 ${formatTime(anchor.subtitleMs)} / 视频 ${formatTime(anchor.videoMs)}",
                                            "Anchor ${idx + 1}: Sub ${formatTime(anchor.subtitleMs)} / Video ${formatTime(anchor.videoMs)}",
                                            "基準点 ${idx + 1}：字幕 ${formatTime(anchor.subtitleMs)} / 動画 ${formatTime(anchor.videoMs)}",
                                            "기준점 ${idx + 1}: 자막 ${formatTime(anchor.subtitleMs)} / 영상 ${formatTime(anchor.videoMs)}",
                                            "錨點 ${idx + 1}：字幕 ${formatTime(anchor.subtitleMs)} / 影片 ${formatTime(anchor.videoMs)}",
                                        ),
                                        style = MaterialTheme.typography.bodySmall.tabular,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(
                                        onClick = { onRemoveAnchor(idx) },
                                        shapes = IconButtonDefaults.shapes(),
                                        modifier = Modifier.handCursor(),
                                    ) {
                                        Icon(Icons.Outlined.DeleteOutline, contentDescription = tr("删除锚点", "Remove anchor", "削除", "삭제", "刪除錨點"), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                val primaryAnchorLabel = when (anchors.size) {
                    0 -> tr("设为锚点 1（片头对准后点按）", "Set Anchor 1 (at start)", "基準点 1 を設定", "기준점 1 설정 (초반)", "設為錨點 1（片頭對準後點按）")
                    1 -> tr("设为锚点 2（计算漂移）", "Set Anchor 2 (compute drift)", "基準点 2 を設定（ドリフト計算）", "기준점 2 설정 (드리프트 계산)", "設為錨點 2（計算漂移）")
                    else -> tr("追加锚点（最小二乘拟合）", "Add anchor (refine fit)", "基準点を追加（精密補正）", "기준점 추가 (정밀 보정)", "追加錨點（最小二乘擬合）")
                }
                Button(
                    onClick = {
                        val wasEmpty = anchors.isEmpty()
                        onAddAnchor()
                        if (wasEmpty && !isLandscape) {
                            onEnterToolbarMode(CalibrationToolbarMode.TwoPointSecondAnchor)
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().handCursor(),
                ) {
                    Text(primaryAnchorLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        // 5. 常用帧率预设（按现象命名）
        PlayerPanelSection(
            title = tr("常用帧率预设", "Frame rate presets", "フレームレート補正", "프레임레이트 프리셋", "常用影格率預設"),
            supportingText = tr(
                "先对准当前台词，再按现象选择；将以当前进度为支点调整流速",
                "Align the current line first, then pick a symptom; speed scales around this timestamp",
                "現在のセリフを合わせてから症状を選んでください。現在位置を基準に速度を調整します",
                "현재 대사를 먼저 맞춘 뒤 증상을 선택하세요. 현재 재생 위치를 기준으로 속도를 조정합니다",
                "先對準當前台詞，再按現象選擇；將以當前進度為支點調整流速",
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
                PhenomenonGroupCard(
                    title = tr("越往后字幕越早", "Subtitles get earlier over time", "後半ほど字幕が早くなる", "뒤로 갈수록 자막이 빨라짐", "越往後字幕越早"),
                    expanded = expandedPhenomenon == SubtitleRatePhenomenon.SubtitlesTooEarly,
                    presets = SubtitleRatePreset.entries.filter { it.phenomenon == SubtitleRatePhenomenon.SubtitlesTooEarly },
                    index = 0,
                    count = 2,
                    onToggle = {
                        expandedPhenomenon = if (expandedPhenomenon == SubtitleRatePhenomenon.SubtitlesTooEarly) null else SubtitleRatePhenomenon.SubtitlesTooEarly
                    },
                    onSelectPreset = onApplyRatePreset,
                )
                PhenomenonGroupCard(
                    title = tr("越往后字幕越晚", "Subtitles get later over time", "後半ほど字幕が遅くなる", "뒤로 갈수록 자막이 느려짐", "越往後字幕越晚"),
                    expanded = expandedPhenomenon == SubtitleRatePhenomenon.SubtitlesTooLate,
                    presets = SubtitleRatePreset.entries.filter { it.phenomenon == SubtitleRatePhenomenon.SubtitlesTooLate },
                    index = 1,
                    count = 2,
                    onToggle = {
                        expandedPhenomenon = if (expandedPhenomenon == SubtitleRatePhenomenon.SubtitlesTooLate) null else SubtitleRatePhenomenon.SubtitlesTooLate
                    },
                    onSelectPreset = onApplyRatePreset,
                )
            }
        }

        // 6. 单窗 Silero VAD 听声对齐
        if (vadState.available) {
            PlayerPanelSection(
                title = tr("听声对齐 (VAD)", "Audio speech alignment (VAD)", "音声自動同期 (VAD)", "음성 자동 정렬 (VAD)", "聽聲對齊 (VAD)"),
                supportingText = tr(
                    "停在对白密集处点击，本地分析附近约 50 秒人声自动对齐",
                    "Pause or play at a dialogue-heavy spot; analyzes ~50 s of nearby speech locally",
                    "会話が多い場面で押してください。前後約 50 秒の音声をローカル解析して自動同期します",
                    "대사가 많은 구간에서 누르세요. 주변 약 50초의 음성을 로컬에서 분석해 자동 정렬합니다",
                    "停在對白密集處點擊，本機分析附近約 50 秒人聲自動對齊",
                ),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (vadState.isRunning) {
                        Surface(
                            shape = ListItemDefaults.segmentedShapes(index = 0, count = 1).shape,
                            color = colors.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = tr("正在分析当前片段人声…", "Analyzing local speech window…", "音声区間を解析中…", "현재 구간 음성 분석 중…", "正在分析目前片段人聲…"),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    TextButton(onClick = onCancelVad, modifier = Modifier.handCursor()) {
                                        Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
                                    }
                                }
                                LinearProgressIndicator(
                                    progress = { vadState.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(5.dp),
                                    strokeCap = StrokeCap.Round,
                                    drawStopIndicator = {},
                                )
                            }
                        }
                    } else {
                        FilledTonalButton(
                            onClick = { onRunVad(false) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().handCursor(),
                        ) {
                            Icon(Icons.Outlined.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(tr("听声对齐当前片段", "Align to speech here", "この区間の音声に合わせる", "현재 구간 음성에 맞추기", "聽聲對齊目前片段"))
                        }
                    }

                    if (vadState.candidates.isNotEmpty()) {
                        AlignmentCandidateRow(
                            candidates = vadState.candidates,
                            onApply = onApplyCandidate,
                        )
                    }
                    vadState.lowConfidenceMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (vadState.canExpandRange && !vadState.isRunning) {
                        TextButton(
                            onClick = { onRunVad(true) },
                            modifier = Modifier.handCursor(),
                        ) {
                            Text(tr("扩大搜索范围（±10 分钟）重试", "Expand search range (±10 min)", "検索範囲を広げて再試行（±10分）", "검색 범위 확대 재시도 (±10분)", "擴大搜尋範圍（±10 分鐘）重試"))
                        }
                    }
                }
            }
        }

        // 7. 恢复原始时间轴
        if (session?.isCalibrated == true || (session?.anchors?.isNotEmpty() == true)) {
            OutlinedButton(
                onClick = onResetToOriginal,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().handCursor(),
            ) {
                Icon(Icons.Outlined.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("恢复原始时间轴", "Restore original timeline", "元のタイムラインに戻す", "원본 타임라인 복원", "還原原始時間軸"))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PhenomenonGroupCard(
    title: String,
    expanded: Boolean,
    presets: List<SubtitleRatePreset>,
    index: Int,
    count: Int,
    onToggle: () -> Unit,
    onSelectPreset: (SubtitleRatePreset) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = ListItemDefaults.segmentedShapes(index = index, count = count).shape
    Surface(
        shape = shape,
        color = if (expanded) colors.secondaryContainer.copy(alpha = 0.5f) else colors.surfaceContainer,
        contentColor = colors.onSurface,
        modifier = Modifier.fillMaxWidth().clip(shape),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickableSafe(onToggle)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .handCursor(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Outlined.Speed, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.primary)
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presets.forEach { preset ->
                        FilledTonalButton(
                            onClick = { onSelectPreset(preset) },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().handCursor(),
                        ) {
                            Text(
                                text = preset.description(),
                                style = MaterialTheme.typography.labelMedium.tabular,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun AlignmentCandidateRow(
    candidates: List<AlignmentCandidate>,
    onApply: (AlignmentCandidate) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = tr("候选对齐偏移（点击预览）：", "Candidate offsets (tap to preview):", "候補オフセット（タップで試用）：", "후보 오프셋 (눌러서 미리보기):", "候選對齊偏移（點擊預覽）："),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            candidates.forEach { cand ->
                FilledTonalButton(
                    onClick = { onApply(cand) },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.heightIn(min = 34.dp).handCursor(),
                ) {
                    Text(
                        text = formatSubtitleDelayDisplay(cand.offsetB),
                        style = MaterialTheme.typography.labelMedium.tabular,
                    )
                }
            }
        }
    }
}

/**
 * 窄屏校准态 M3 Expressive 浮动工具栏：接入 `PlayerBottomStack`，随底栏自动抬升不遮挡进度条拖拽。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SubtitleCalibrationFloatingToolbar(
    mode: CalibrationToolbarMode,
    onRewind5s: () -> Unit,
    onPrimaryAction: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (mode == CalibrationToolbarMode.None) return
    val primaryLabel = when (mode) {
        CalibrationToolbarMode.CuePicker -> tr("选这一句", "Pick cue", "このセリフを選ぶ", "이 대사 선택", "選這一句")
        CalibrationToolbarMode.TwoPointSecondAnchor -> tr("设为锚点 2", "Set Anchor 2", "基準点 2 に設定", "기준점 2 설정", "設為錨點 2")
        CalibrationToolbarMode.None -> ""
    }
    HorizontalFloatingToolbar(
        expanded = true,
        colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
        modifier = modifier,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Subtitles,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            TextButton(
                onClick = onRewind5s,
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.handCursor(),
            ) {
                Text("-5s", style = MaterialTheme.typography.labelLarge.tabular)
            }
            Button(
                onClick = onPrimaryAction,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.handCursor(),
            ) {
                Text(primaryLabel, maxLines = 1)
            }
            IconButton(
                onClick = onCancel,
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.handCursor(),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = tr("取消", "Cancel", "キャンセル", "취소", "取消"),
                )
            }
        }
    }
}

@Composable
private fun Modifier.clickableSafe(onClick: () -> Unit): Modifier =
    clickable(onClick = onClick)
