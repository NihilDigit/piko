package dev.piko.ui.screens.player

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.SubtitleSaveActionKind
import dev.piko.shared.media.subtitle.DriveSubtitleSaveResult
import dev.piko.shared.media.subtitle.SaveConflictStrategy
import dev.piko.ui.platform.PikoPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Stable
class SubtitleCalibrationHostController(
    private val state: PlayerScreenState,
    private val scope: CoroutineScope,
    private val snackbarHostState: SnackbarHostState,
    private val platform: PikoPlatform,
    private val localExportDirProvider: () -> String? = { null },
) {
    var showSaveDialog by mutableStateOf(false)
        private set
    var pendingSaveFailure by mutableStateOf<DriveSubtitleSaveResult?>(null)
        private set
    private var pendingRetryBakedBytes: ByteArray? = null

    var pendingUnsavedAction by mutableStateOf<(() -> Unit)?>(null)
        private set
    var dontRemindUnsavedOnline by mutableStateOf(false)

    fun triggerSaveOrExport() {
        when (state.activeSubtitleSaveActionKind) {
            SubtitleSaveActionKind.None -> return
            SubtitleSaveActionKind.ExportOnly -> {
                scope.launch {
                    val fileName = state.suggestedSubtitleSaveFileName() ?: "subtitle.srt"
                    val bytes = state.bakeActiveSubtitleBytes()
                    if (bytes == null) {
                        showNotice(tr("无法读取字幕内容", "Unable to read subtitle content", "字幕を読み込めません", "자막 내용을 읽을 수 없습니다", "無法讀取字幕內容"))
                        return@launch
                    }
                    val ok = platform.exportSubtitleFile(
                        fileName = fileName,
                        bytes = bytes,
                        suggestedDir = localExportDirProvider(),
                    )
                    if (ok) {
                        showNotice(tr("已导出字幕", "Subtitle exported", "字幕をエクスポートしました", "자막을 내보냈습니다", "已匯出字幕"))
                    } else {
                        showNotice(tr("导出字幕失败", "Failed to export subtitle", "字幕のエクスポートに失敗しました", "자막 내보내기 실패", "匯出字幕失敗"))
                    }
                }
            }
            SubtitleSaveActionKind.SaveOnlineToDrive, SubtitleSaveActionKind.BakeDriveSubtitle -> {
                if (state.isActiveSubtitleSavedInThisSession()) {
                    scope.launch {
                        val name = state.suggestedSubtitleSaveFileName()
                        val res = state.saveActiveSubtitleToDrive(
                            desiredName = name,
                            conflictStrategy = SaveConflictStrategy.ReplaceExisting,
                        )
                        if (res is DriveSubtitleSaveResult.Saved) {
                            showNotice(
                                tr(
                                    "已更新 ${res.fileName}",
                                    "Updated ${res.fileName}",
                                    "${res.fileName} を更新しました",
                                    "${res.fileName} 업데이트됨",
                                    "已更新 ${res.fileName}",
                                ),
                            )
                        } else {
                            pendingRetryBakedBytes = state.bakeActiveSubtitleBytes()
                            pendingSaveFailure = res
                            showSaveDialog = true
                        }
                    }
                } else {
                    pendingSaveFailure = null
                    pendingRetryBakedBytes = null
                    showSaveDialog = true
                }
            }
        }
    }

    fun guardUnsavedOnlineBefore(action: () -> Unit) {
        if (state.hasUnsavedOnlineSubtitleCalibration && !dontRemindUnsavedOnline) {
            pendingUnsavedAction = action
        } else {
            action()
        }
    }

    fun confirmSave(desiredName: String, strategy: SaveConflictStrategy) {
        scope.launch {
            val bakedSnapshot = state.bakeActiveSubtitleBytes()
            val result = state.saveActiveSubtitleToDrive(
                desiredName = desiredName,
                conflictStrategy = strategy,
            )
            if (result is DriveSubtitleSaveResult.Saved) {
                showSaveDialog = false
                pendingSaveFailure = null
                pendingRetryBakedBytes = null
                showNotice(
                    tr(
                        "已保存至网盘：${result.fileName}",
                        "Saved to Drive: ${result.fileName}",
                        "ドライブに保存しました：${result.fileName}",
                        "드라이브에 저장됨: ${result.fileName}",
                        "已儲存至雲端：${result.fileName}",
                    ),
                )
            } else {
                pendingRetryBakedBytes = bakedSnapshot
                pendingSaveFailure = result
            }
        }
    }

    fun retryFailure(failure: DriveSubtitleSaveResult) {
        scope.launch {
            val baked = pendingRetryBakedBytes ?: state.bakeActiveSubtitleBytes() ?: return@launch
            val result = state.retryPendingSubtitleSave(failure, baked)
            if (result is DriveSubtitleSaveResult.Saved) {
                showSaveDialog = false
                pendingSaveFailure = null
                pendingRetryBakedBytes = null
                showNotice(
                    tr(
                        "已保存至网盘：${result.fileName}",
                        "Saved to Drive: ${result.fileName}",
                        "ドライブに保存しました：${result.fileName}",
                        "드라이브에 저장됨: ${result.fileName}",
                        "已儲存至雲端：${result.fileName}",
                    ),
                )
            } else {
                pendingSaveFailure = result
            }
        }
    }

    fun dismissSaveDialog() {
        showSaveDialog = false
        pendingSaveFailure = null
        pendingRetryBakedBytes = null
    }

    fun dismissUnsavedDialog() {
        pendingUnsavedAction = null
    }

    fun discardUnsavedAndProceed() {
        val action = pendingUnsavedAction
        pendingUnsavedAction = null
        action?.invoke()
    }

    fun saveFromUnsavedDialog() {
        pendingUnsavedAction = null
        triggerSaveOrExport()
    }

    private fun showNotice(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short,
            )
        }
    }
}

@Composable
fun rememberSubtitleCalibrationHostController(
    state: PlayerScreenState,
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
    platform: PikoPlatform,
    localExportDirProvider: () -> String? = { null },
): SubtitleCalibrationHostController {
    val controller = remember(state, snackbarHostState, platform) {
        SubtitleCalibrationHostController(
            state = state,
            scope = scope,
            snackbarHostState = snackbarHostState,
            platform = platform,
            localExportDirProvider = localExportDirProvider,
        )
    }

    LaunchedEffect(state, snackbarHostState) {
        state.calibrationFeedback.collect { fb ->
            snackbarHostState.currentSnackbarData?.dismiss()
            val actionLabel = if (fb.canUndo) {
                tr("撤销", "Undo", "元に戻す", "실행 취소", "復原")
            } else {
                null
            }
            val res = snackbarHostState.showSnackbar(
                message = fb.message,
                actionLabel = actionLabel,
                duration = SnackbarDuration.Short,
            )
            if (res == SnackbarResult.ActionPerformed && fb.canUndo) {
                state.undoLastSubtitleCalibration()
            }
        }
    }

    return controller
}

@Composable
fun SubtitleCalibrationDialogsHost(
    controller: SubtitleCalibrationHostController,
    state: PlayerScreenState,
) {
    val session = state.calibrationSession
    if (controller.showSaveDialog && session != null) {
        SubtitleSaveDialog(
            initialFileName = state.suggestedSubtitleSaveFileName() ?: session.handle?.originalFileName ?: "subtitle.srt",
            session = session,
            isOriginQuality = state.isCurrentPlaybackOrigin,
            isSaving = state.isSavingSubtitleToDrive,
            pendingFailure = controller.pendingSaveFailure,
            onProbeConflict = state::probeSubtitleSaveConflict,
            onConfirmSave = controller::confirmSave,
            onRetryFailure = controller::retryFailure,
            onDismiss = controller::dismissSaveDialog,
        )
    }
    if (controller.pendingUnsavedAction != null) {
        UnsavedOnlineSubtitleDialog(
            onSaveToDrive = controller::saveFromUnsavedDialog,
            onDiscard = controller::discardUnsavedAndProceed,
            onCancel = controller::dismissUnsavedDialog,
            dontRemindAgain = controller.dontRemindUnsavedOnline,
            onDontRemindAgainChanged = { controller.dontRemindUnsavedOnline = it },
        )
    }
}
