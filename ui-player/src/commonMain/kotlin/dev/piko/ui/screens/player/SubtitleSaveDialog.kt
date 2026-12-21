package dev.piko.ui.screens.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.formatSubtitleDelayDisplay
import dev.piko.shared.media.subtitle.DriveSubtitleSaveResult
import dev.piko.shared.media.subtitle.SaveConflictProbe
import dev.piko.shared.media.subtitle.SaveConflictStrategy
import dev.piko.shared.media.subtitle.SubtitleCalibrationMath
import dev.piko.shared.media.subtitle.SubtitleCalibrationSession
import dev.piko.shared.media.subtitle.SubtitleOrigin
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.theme.tabular
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SubtitleSaveDialog(
    initialFileName: String,
    session: SubtitleCalibrationSession,
    isOriginQuality: Boolean,
    isSaving: Boolean,
    pendingFailure: DriveSubtitleSaveResult?,
    onProbeConflict: suspend (String) -> Result<SaveConflictProbe>?,
    onConfirmSave: (desiredName: String, strategy: SaveConflictStrategy) -> Unit,
    onRetryFailure: (DriveSubtitleSaveResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isDriveWriteback = session.handle?.origin is SubtitleOrigin.Drive
    var fileName by remember(initialFileName) { mutableStateOf(initialFileName) }
    var strategy by remember(isDriveWriteback) {
        mutableStateOf(if (isDriveWriteback) SaveConflictStrategy.ReplaceExisting else SaveConflictStrategy.SaveAsNew)
    }
    var isProbing by remember(initialFileName) { mutableStateOf(initialFileName.trim().isNotEmpty()) }
    var probeResult by remember { mutableStateOf<SaveConflictProbe?>(null) }
    var probeError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(fileName, initialFileName, isDriveWriteback) {
        val trimmed = fileName.trim()
        probeResult = null
        probeError = null
        strategy = if (isDriveWriteback && trimmed == initialFileName.trim()) {
            SaveConflictStrategy.ReplaceExisting
        } else {
            SaveConflictStrategy.SaveAsNew
        }
        if (trimmed.isEmpty()) {
            isProbing = false
            return@LaunchedEffect
        }
        isProbing = true
        delay(300L)
        val res = onProbeConflict(trimmed)
        isProbing = false
        if (res == null) {
            probeResult = null
        } else {
            res.onSuccess { probeResult = it }
                .onFailure { probeError = it.message }
        }
    }

    val calibrationSummary = remember(session.scaleA, session.effectiveOffsetB, session.isCalibrated) {
        if (!session.isCalibrated) {
            null
        } else {
            buildList {
                val offset = session.effectiveOffsetB
                if (offset > 0L) {
                    val fmt = formatSubtitleDelayDisplay(offset)
                    add(tr("延后 $fmt", "Delayed $fmt", "遅延 $fmt", "지연 $fmt", "延後 $fmt"))
                } else if (offset < 0L) {
                    val fmt = formatSubtitleDelayDisplay(offset)
                    add(tr("提前 $fmt", "Earlier $fmt", "早め $fmt", "빠르게 $fmt", "提前 $fmt"))
                }
                if (session.hasSlope) {
                    val rateStr = SubtitleCalibrationMath.formatScaleFactor(session.scaleA)
                    add(tr("速率 $rateStr", "Rate $rateStr", "速度 $rateStr", "속도 $rateStr", "速率 $rateStr"))
                }
            }.joinToString(" / ")
        }
    }

    val title = if (isDriveWriteback) {
        tr("固化写回网盘字幕", "Save calibrated subtitle", "校正済み字幕を書き戻す", "보정된 자막 드라이브에 저장", "固化寫回雲端字幕")
    } else {
        tr("存回网盘同级目录", "Save subtitle to Drive", "同じフォルダーに字幕を保存", "같은 폴더에 자막 저장", "存回雲端同級目錄")
    }

    PikoDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = tr(
                        "目标目录：视频同级目录",
                        "Destination: Same folder as video",
                        "保存先：動画と同じフォルダー",
                        "대상 폴더: 동영상과 같은 폴더",
                        "目標目錄：影片同級目錄",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    enabled = !isSaving && pendingFailure == null,
                    singleLine = true,
                    label = { Text(tr("文件名", "File name", "ファイル名", "파일 이름", "檔案名稱")) },
                    modifier = Modifier.fillMaxWidth(),
                )

                if (calibrationSummary != null) {
                    Text(
                        text = tr(
                            "将写入校准：$calibrationSummary",
                            "Calibration to bake: $calibrationSummary",
                            "反映する校正：$calibrationSummary",
                            "반영할 보정: $calibrationSummary",
                            "將寫入校準：$calibrationSummary",
                        ),
                        style = MaterialTheme.typography.bodySmall.tabular,
                        color = colors.primary,
                    )
                }

                if (!isOriginQuality) {
                    Text(
                        text = tr(
                            "提示：当前为转码画质，与原画或外部播放器可能存在 0.2 到 1.5 秒起点偏差，建议切回原画校准后保存。",
                            "Note: Transcoded streams may differ by 0.2 to 1.5 s from Original or external players; calibrating on Original is recommended.",
                            "注意：変換画質ではオリジナルや外部プレーヤーと 0.2 から 1.5 秒ずれる場合があります。オリジナル画質での校正をおすすめします。",
                            "참고: 변환 화질은 원본이나 외부 플레이어와 0.2~1.5초 차이가 날 수 있으므로 원본 화질에서 보정 후 저장하는 것이 좋습니다.",
                            "提示：目前為轉碼畫質，與原畫或外部播放器可能存在 0.2 到 1.5 秒起點偏差，建議切回原畫校準後儲存。",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }

                when {
                    pendingFailure is DriveSubtitleSaveResult.SavedAsTempTrashFailed -> {
                        Text(
                            text = tr(
                                "已另存为 ${pendingFailure.tempFileName}，但旧版未替换：${pendingFailure.cause.message ?: ""}",
                                "Saved as ${pendingFailure.tempFileName}, but failed to remove old version.",
                                "${pendingFailure.tempFileName} として保存しましたが、旧版の移動に失敗しました。",
                                "${pendingFailure.tempFileName}(으)로 저장되었으나 이전 버전을 휴지통으로 옮기지 못했습니다.",
                                "已另存為 ${pendingFailure.tempFileName}，但舊版未替換。",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    pendingFailure is DriveSubtitleSaveResult.SavedAsTempRenameFailed -> {
                        Text(
                            text = tr(
                                "新字幕已保存为 ${pendingFailure.tempFileName}，改名失败，请点击重试或稍后手动改名。",
                                "Saved as ${pendingFailure.tempFileName}, but rename failed. Retry or rename manually.",
                                "${pendingFailure.tempFileName} として保存しましたが、リネームに失敗しました。",
                                "새 자막이 ${pendingFailure.tempFileName}(으)로 저장되었으나 이름 변경에 실패했습니다.",
                                "新字幕已儲存為 ${pendingFailure.tempFileName}，改名失敗，請點擊重試或稍後手動改名。",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    pendingFailure is DriveSubtitleSaveResult.Failed -> {
                        Text(
                            text = pendingFailure.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    isProbing -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompactProgressIndicator(modifier = Modifier.size(16.dp))
                            Text(
                                text = tr("正在检查同目录文件名…", "Checking folder for conflicts…", "同名ファイルを確認中…", "동일 이름 확인 중…", "正在檢查同目錄檔案名稱…"),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    probeError != null -> {
                        Text(
                            text = probeError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    probeResult?.existingFileId != null -> {
                        val existingName = probeResult?.existingFileName ?: fileName.trim()
                        val newName = probeResult?.suggestedNewName ?: fileName.trim()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = tr(
                                    "同目录已存在同名文件：$existingName",
                                    "File already exists: $existingName",
                                    "同名ファイルが存在します：$existingName",
                                    "같은 이름의 파일이 이미 있습니다: $existingName",
                                    "同目錄已存在同名檔案：$existingName",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                            ConflictOptionRow(
                                label = tr(
                                    "替换已有（旧版移入回收站）",
                                    "Replace existing (move old to Trash)",
                                    "既存を置換（旧版はゴミ箱へ移動）",
                                    "기존 파일 교체 (이전 파일은 휴지통으로 이동)",
                                    "替換已有（舊版移入回收站）",
                                ),
                                selected = strategy == SaveConflictStrategy.ReplaceExisting,
                                index = 0,
                                count = 2,
                                onClick = { strategy = SaveConflictStrategy.ReplaceExisting },
                            )
                            ConflictOptionRow(
                                label = tr(
                                    "另存为新文件（$newName）",
                                    "Save as new file ($newName)",
                                    "別名で保存（$newName）",
                                    "새 파일로 저장 ($newName)",
                                    "另存為新檔案（$newName）",
                                ),
                                selected = strategy == SaveConflictStrategy.SaveAsNew,
                                index = 1,
                                count = 2,
                                onClick = { strategy = SaveConflictStrategy.SaveAsNew },
                            )
                        }
                    }
                    else -> {
                        // 预留稳定提示槽，防止状态变化引起 Dialog 高度大幅跳动
                        Text(
                            text = tr(
                                "将保存为标准 UTF-8 字幕，可在外部播放器直接使用。",
                                "Saves as standard UTF-8 subtitle ready for external players.",
                                "標準 UTF-8 字幕として保存し、外部プレーヤーでもそのまま使えます。",
                                "표준 UTF-8 자막으로 저장되어 외부 플레이어에서도 바로 사용할 수 있습니다.",
                                "將儲存為標準 UTF-8 字幕，可在外部播放器直接使用。",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (pendingFailure is DriveSubtitleSaveResult.SavedAsTempTrashFailed ||
                pendingFailure is DriveSubtitleSaveResult.SavedAsTempRenameFailed
            ) {
                PikoDialogConfirm(
                    label = tr("重试", "Retry", "再試行", "다시 시도", "重試"),
                    enabled = !isSaving,
                    onClick = { onRetryFailure(pendingFailure) },
                )
            } else {
                PikoDialogConfirm(
                    label = if (isSaving) {
                        tr("保存中…", "Saving…", "保存中…", "저장 중…", "儲存中…")
                    } else {
                        tr("保存", "Save", "保存", "저장", "儲存")
                    },
                    enabled = !isSaving && !isProbing && fileName.isNotBlank(),
                    onClick = { onConfirmSave(fileName.trim(), strategy) },
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSaving,
                modifier = Modifier.handCursor(),
            ) {
                Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConflictOptionRow(
    label: String,
    selected: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = ListItemDefaults.segmentedShapes(index = index, count = count).shape
    Surface(
        shape = shape,
        color = if (selected) colors.secondaryContainer else colors.surfaceContainer,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .handCursor(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected, onClick = null)
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun UnsavedOnlineSubtitleDialog(
    onSaveToDrive: () -> Unit,
    onDiscard: () -> Unit,
    onCancel: () -> Unit,
    onDontRemindAgainChanged: (Boolean) -> Unit,
    dontRemindAgain: Boolean,
) {
    PikoDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                tr(
                    "有未保存的字幕校准",
                    "Unsaved subtitle calibration",
                    "未保存の字幕校正があります",
                    "저장되지 않은 자막 보정이 있습니다",
                    "有未儲存的字幕校準",
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = tr(
                        "离开或切换后，当前在线字幕的时间轴调整将丢失。",
                        "Your online subtitle calibration is only in memory and will be lost if you leave or switch.",
                        "移動または切り替えると、現在のオンライン字幕の校正内容は失われます。",
                        "나가거나 전환하면 현재 온라인 자막의 시간축 조정이 사라집니다.",
                        "離開或切換後，目前線上字幕的時間軸調整將會遺失。",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .toggleable(
                            value = dontRemindAgain,
                            role = Role.Checkbox,
                            onValueChange = onDontRemindAgainChanged,
                        )
                        .padding(vertical = 4.dp)
                        .handCursor(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = dontRemindAgain, onCheckedChange = null)
                    Text(
                        text = tr("不再提醒", "Don't remind me again", "今後表示しない", "다시 알리지 않기", "不再提醒"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            PikoDialogConfirm(
                label = tr("存回网盘", "Save to Drive", "ドライブに保存", "드라이브에 저장", "存回雲端"),
                onClick = onSaveToDrive,
            )
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onCancel, modifier = Modifier.handCursor()) {
                    Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
                }
                TextButton(onClick = onDiscard, modifier = Modifier.handCursor()) {
                    Text(tr("放弃", "Discard", "破棄", "버리기", "放棄"))
                }
            }
        },
    )
}
