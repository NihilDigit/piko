package dev.piko.ui.screens.settings

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SnackbarHostState
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.rememberTransientFlag
import dev.piko.ui.components.showError
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.piko.download.DownloadStatus
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.ObserveMessages
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.PikoBrandIcons
import dev.piko.ui.i18n.stringResource
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.resources.*
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.tabular
import dev.piko.update.AvailableUpdate
import dev.piko.update.UpdateDialog
import dev.piko.update.UpdateDownloadProgressBlock
import dev.piko.update.UpdateInterruptDownloadsDialog
import dev.piko.update.UpdateStatus
import dev.piko.update.formatVersionBadge
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.getString

/**
 * 关于：版本与更新、项目链接、自动检查更新与日志。有「我的」页时放在那里，设置入口的下面；
 * 有整条侧边栏的宽窗口里没有「我的」页，与账号一样收进设置。
 *
 * 更新对话框与更新器的提示随它走：更新器的一次性提示多由对话框里的操作引起，放在别处就没人接。
 * [snackbarHostState] 取宿主页面的，清除日志与更新器的提示都显示在那里。
 */
@Composable
internal fun AboutSection(snackbarHostState: SnackbarHostState, modifier: Modifier = Modifier) {
    val platform = LocalPikoPlatform.current
    val services = LocalPikoServices.current
    val sessionManager = services.preferences
    val downloadManager = services.downloadManager
    val updater = platform.updater
    val scope = rememberCoroutineScope()
    var updateInSheet by remember { mutableStateOf<AvailableUpdate?>(null) }
    var confirmRestartUpdate by remember { mutableStateOf<AvailableUpdate?>(null) }
    var showShineOnEasterEgg by remember { mutableStateOf(false) }
    updater?.let { ObserveMessages(it.messages, snackbarHostState) }

    SettingsGroup(title = null, modifier = modifier) {
        AboutCard(
            version = platform.appVersion,
            updateStatus = updater?.status,
            onUpdateClick = {
                if (updater == null) return@AboutCard
                when (val current = updater.status) {
                    is UpdateStatus.Available -> updateInSheet = current.update
                    is UpdateStatus.Downloading -> updateInSheet = current.update
                    is UpdateStatus.Installing -> updateInSheet = current.update
                    is UpdateStatus.ReadyToRestart -> {
                        val hasActiveDownloads = downloadManager.tasks.value.values.any {
                            it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PENDING
                        }
                        if (hasActiveDownloads) {
                            confirmRestartUpdate = current.update
                        } else {
                            scope.launch { updater.restartToInstall(current.update) }
                        }
                    }
                    is UpdateStatus.Failed -> current.update?.let { updateInSheet = it }
                        ?: scope.launch { updater.check() }
                    else -> scope.launch { updater.check() }
                }
            },
            onOpenRepository = { platform.openUrl(REPOSITORY_URL) },
            onOpenChannel = { platform.openUrl(CHANNEL_URL) },
            onOpenEasterEgg = { showShineOnEasterEgg = true },
        )
    }

    SettingsGroup(title = null, modifier = modifier) {
        // 没有应用内更新的平台不给这个开关
        if (updater != null) {
            val autoCheckUpdates by sessionManager.autoCheckUpdatesFlow.collectAsState(initial = true)
            SettingsSwitchRow(
                icon = Icons.Outlined.SystemUpdate,
                title = tr("自动检查更新", "Check for updates automatically", "更新を自動確認", "업데이트 자동 확인", "自動檢查更新"),
                supporting = tr("启动时检查，有新版本时提示", "Check at startup and notify when an update is available", "起動時に確認し、新しいバージョンがあれば通知", "시작 시 확인하고 새 버전이 있으면 알림", "啟動時檢查，有新版本時通知"),
                checked = autoCheckUpdates,
                onCheckedChange = { scope.launch { sessionManager.setAutoCheckUpdates(it) } },
            )
        }
        var exportingLogs by remember { mutableStateOf(false) }
        SettingsRow(
            icon = Icons.Outlined.BugReport,
            title = tr("导出日志", "Export logs", "ログをエクスポート", "로그 내보내기", "匯出日誌"),
            supporting = tr("反馈问题时附上，不含文件名与账号机密", "Attach when reporting issues; file names and account secrets are excluded", "問題報告時に添付してください。ファイル名やアカウントの機密情報は含みません", "문제 보고 시 첨부하세요. 파일 이름 및 계정 비밀 정보는 포함되지 않습니다", "回報問題時附上，不含檔案名稱與帳號機密"),
            enabled = !exportingLogs,
            onClick = {
                if (exportingLogs) return@SettingsRow
                exportingLogs = true
                scope.launch {
                    try {
                        if (!exportLogs(platform)) {
                            snackbarHostState.showError(
                                tr("导出日志失败", "Failed to export logs", "ログのエクスポートに失敗しました", "로그 내보내기에 실패했습니다", "匯出日誌失敗"),
                            )
                        }
                    } finally {
                        exportingLogs = false
                    }
                }
            },
            trailing = if (exportingLogs) {
                { CompactProgressIndicator(size = 18.dp) }
            } else {
                null
            },
        )
        // 全量日志留七天、警告与错误留三十天；这里给的是复现前手动清空一次，导出时就只含本次经过
        val logsCleared = rememberTransientFlag()
        SettingsNavigationRow(
            icon = Icons.Outlined.History,
            title = tr("清除日志", "Clear logs", "ログを消去", "로그 지우기", "清除日誌"),
            supporting = if (logsCleared.active) {
                stringResource(Res.string.text_logs_cleared)
            } else {
                tr("日志保留七天，复现问题前可先清空", "Logs are kept for seven days. Clear them before reproducing an issue", "ログは7日間保持されます。問題を再現する前に消去できます", "로그는 7일간 보관됩니다. 문제 재현 전에 지울 수 있습니다", "日誌保留七天，重現問題前可先清空")
            },
            onClick = {
                scope.launch {
                    PikoLog.clear()
                    logsCleared.trigger()
                }
            },
            trailingIcon = if (logsCleared.active) Icons.Outlined.Check else null,
        )
    }

    if (updater != null) {
        updateInSheet?.let { update ->
            // 与开屏提示同一个对话框，这里不给「忽略此版本」：是用户自己点进来看的
            UpdateDialog(updater = updater, update = update, onDismiss = { updateInSheet = null })
        }
        confirmRestartUpdate?.let { update ->
            UpdateInterruptDownloadsDialog(
                onConfirm = {
                    confirmRestartUpdate = null
                    scope.launch { updater.restartToInstall(update) }
                },
                onDismiss = { confirmRestartUpdate = null },
            )
        }
    }

    if (showShineOnEasterEgg) {
        ShineOnVinylEasterEgg(onDismiss = { showShineOnEasterEgg = false })
    }
}

private const val REPOSITORY_URL = "https://github.com/NihilDigit/piko"

// 更新与公告发在这个频道里，应用内不另做公告栏
private const val CHANNEL_URL = "https://t.me/piko_dev"

/** 开头写明版本与运行环境，收到的人不必再问；文件名带时间，多次导出不会互相覆盖。 */
private suspend fun exportLogs(platform: PikoPlatform): Boolean {
    val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    fun Int.pad() = toString().padStart(2, '0')
    val stamp = "${now.year}${now.month.number.pad()}${now.day.pad()}-${now.hour.pad()}${now.minute.pad()}${now.second.pad()}"
    val header = tr("Piko ${platform.appVersion}\n${platform.deviceSummary}\n导出于 $now\n\n", "Piko ${platform.appVersion}\n${platform.deviceSummary}\nExported at $now\n\n", "Piko ${platform.appVersion}\n${platform.deviceSummary}\nエクスポート日時 $now\n\n", "Piko ${platform.appVersion}\n${platform.deviceSummary}\n내보낸 시각 $now\n\n", "Piko ${platform.appVersion}\n${platform.deviceSummary}\n匯出於 $now\n\n")
    return platform.exportLog("piko-log-$stamp.txt", header + PikoLog.export())
}

/**
 * 版本、更新状态（含内嵌波浪进度条与实时遥测）与两个外部链接放在一张卡片里。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutCard(
    version: String,
    /** 没有应用内更新的平台为 null，不显示更新按钮。 */
    updateStatus: UpdateStatus?,
    onUpdateClick: () -> Unit,
    onOpenRepository: () -> Unit,
    onOpenChannel: () -> Unit,
    onOpenEasterEgg: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    var easterEggTaps by remember { mutableIntStateOf(0) }
    var lastTapMs by remember { mutableLongStateOf(0L) }

    // 超过 2.2 秒无后续点击时，进度弧平滑收起复原
    LaunchedEffect(easterEggTaps, lastTapMs) {
        if (easterEggTaps > 0) {
            delay(2200L)
            easterEggTaps = 0
        }
    }

    val ringSweep by animateFloatAsState(
        targetValue = (easterEggTaps.coerceIn(0, 3) / 3f) * 360f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = 0.72f),
        label = "aboutEasterEggSweep",
    )
    val badgeScale by animateFloatAsState(
        targetValue = 1f + easterEggTaps * 0.03f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = 0.55f),
        label = "aboutBadgeScale",
    )

    fun handleBrandTap() {
        val now = Clock.System.now().toEpochMilliseconds()
        val next = if (now - lastTapMs <= 2200L) easterEggTaps + 1 else 1
        lastTapMs = now
        if (next >= 3) {
            easterEggTaps = 0
            onOpenEasterEgg()
        } else {
            easterEggTaps = next
        }
    }

    SettingsCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 第一行：左侧品牌徽章 + Piko（及更新状态），版本号胶囊居于卡片右上角
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .graphicsLayer {
                            scaleX = badgeScale
                            scaleY = badgeScale
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (ringSweep > 1f) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val strokeW = 2.4.dp.toPx()
                            val inset = strokeW * 0.5f
                            val arcSize = Size(size.width - strokeW, size.height - strokeW)
                            val brush = if (isEInk) {
                                Brush.sweepGradient(listOf(Color.Black, Color.Black))
                            } else {
                                Brush.sweepGradient(
                                    colors = listOf(
                                        Color(0xFFE86F82),
                                        Color(0xFF70ACE0),
                                        Color(0xFF3CA688),
                                        Color(0xFFF0B436),
                                        Color(0xFFE86F82),
                                    ),
                                )
                            }
                            drawArc(
                                brush = brush,
                                startAngle = -90f,
                                sweepAngle = ringSweep,
                                useCenter = false,
                                topLeft = Offset(inset, inset),
                                size = arcSize,
                                style = Stroke(width = strokeW, cap = StrokeCap.Round),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (isEInk) Color.White else colors.primaryContainer)
                            .clickable(onClick = ::handleBrandTap),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            PikoBrandIcons.Glyph,
                            contentDescription = null,
                            tint = if (isEInk) Color.Black else colors.onPrimaryContainer,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "Piko",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    updateStatus?.let { status ->
                        aboutUpdateStatusLine(status)?.let { (text, emphasis) ->
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodySmall.tabular,
                                color = when (emphasis) {
                                    UpdateEmphasis.Normal -> colors.onSurfaceVariant
                                    UpdateEmphasis.Positive -> colors.primary
                                    UpdateEmphasis.Error -> colors.error
                                },
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Surface(
                    onClick = ::handleBrandTap,
                    shape = CircleShape,
                    color = if (isEInk) Color.White else colors.surfaceContainerHighest,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                    modifier = Modifier.align(Alignment.Top),
                ) {
                    Text(
                        text = formatVersionBadge(version),
                        style = MaterialTheme.typography.labelMedium.tabular,
                        color = if (isEInk) Color.Black else colors.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            if (updateStatus is UpdateStatus.Downloading) {
                UpdateDownloadProgressBlock(status = updateStatus)
            }

            // 第二行：统一紧凑操作行（左侧更新按钮 + 中间频道按钮 + 右侧纯 GitHub 图标按钮）
            val iconActionColors = if (isEInk) {
                IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                )
            } else {
                IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurface,
                )
            }
            val linkButtonColors = if (isEInk) {
                ButtonDefaults.filledTonalButtonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                )
            } else {
                ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurface,
                )
            }
            val linkButtonBorder = if (isEInk) BorderStroke(1.dp, colors.outline) else null

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (updateStatus != null) {
                    val isPrimaryAction = updateStatus is UpdateStatus.Available || updateStatus is UpdateStatus.ReadyToRestart
                    val actionLabel = when (updateStatus) {
                        is UpdateStatus.Available -> tr("查看更新", "Update", "更新あり", "업데이트", "查看更新")
                        is UpdateStatus.ReadyToRestart -> tr("重启更新", "Restart", "再起動", "재시작", "重啟更新")
                        is UpdateStatus.Downloading, is UpdateStatus.Installing -> tr("查看进度", "Progress", "進行状況", "진행률", "查看進度")
                        else -> tr("检查更新", "Updates", "更新", "업데이트", "檢查更新")
                    }
                    if (isPrimaryAction) {
                        Button(
                            onClick = onUpdateClick,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(actionLabel, maxLines = 1)
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onUpdateClick,
                            enabled = updateStatus != UpdateStatus.Checking,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            colors = if (isEInk) {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color.White,
                                    contentColor = Color.Black,
                                    disabledContainerColor = Color.White,
                                    disabledContentColor = Color(0xFF555555),
                                )
                            } else {
                                ButtonDefaults.filledTonalButtonColors()
                            },
                            border = if (isEInk) {
                                BorderStroke(1.dp, if (updateStatus != UpdateStatus.Checking) Color.Black else Color(0xFF555555))
                            } else {
                                null
                            },
                        ) {
                            if (updateStatus == UpdateStatus.Checking) {
                                // 检查期间按钮处于禁用态，使用 onSurfaceVariant 保证对比度不低于 3:1
                                CompactProgressIndicator(
                                    size = 18.dp,
                                    color = if (isEInk) Color(0xFF555555) else colors.onSurfaceVariant,
                                )
                            } else {
                                Icon(Icons.Outlined.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(actionLabel, maxLines = 1)
                            if (updateStatus is UpdateStatus.Failed && updateStatus.update != null) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Badge(containerColor = colors.error)
                            }
                        }
                    }
                }

                FilledTonalButton(
                    onClick = onOpenChannel,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    colors = linkButtonColors,
                    border = linkButtonBorder,
                ) {
                    Icon(Icons.Outlined.Campaign, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(tr("频道", "Channel", "チャンネル", "채널", "頻道"), maxLines = 1)
                }

                val repoLabel = stringResource(Res.string.text_source_code)
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                    tooltip = { PlainTooltip { Text(repoLabel) } },
                    state = rememberTooltipState(),
                ) {
                    FilledTonalIconButton(
                        onClick = onOpenRepository,
                        colors = iconActionColors,
                        modifier = Modifier
                            .size(40.dp)
                            .then(if (isEInk) Modifier.border(1.dp, colors.outline, CircleShape) else Modifier),
                    ) {
                        Icon(
                            PikoBrandIcons.GitHub,
                            contentDescription = repoLabel,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

private enum class UpdateEmphasis { Normal, Positive, Error }

/** 更新状态写在版本号下面一行；还没检查过时不写。不重复下方进度条或主按钮已表达的同义文案。 */
@Composable
private fun aboutUpdateStatusLine(status: UpdateStatus): Pair<String, UpdateEmphasis>? = when (status) {
    UpdateStatus.Idle -> null
    UpdateStatus.Checking -> stringResource(Res.string.updater_checking) to UpdateEmphasis.Normal
    UpdateStatus.UpToDate -> stringResource(Res.string.updater_up_to_date) to UpdateEmphasis.Normal
    is UpdateStatus.Available -> stringResource(Res.string.updater_available_version, formatVersionBadge(status.update.version)) to UpdateEmphasis.Positive
    is UpdateStatus.Downloading -> {
        val base = stringResource(Res.string.updater_updating_to, formatVersionBadge(status.update.version))
        val text = status.modeLabel?.takeIf { it.isNotBlank() }?.let { "$base ($it)" } ?: base
        text to UpdateEmphasis.Normal
    }
    is UpdateStatus.Installing -> stringResource(Res.string.text_waiting_to_install) to UpdateEmphasis.Normal
    is UpdateStatus.ReadyToRestart -> "${formatVersionBadge(status.update.version)} ${stringResource(Res.string.updater_ready_short)}" to UpdateEmphasis.Positive
    is UpdateStatus.Failed -> status.message to UpdateEmphasis.Error
}
