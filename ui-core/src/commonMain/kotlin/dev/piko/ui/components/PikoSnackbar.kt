package dev.piko.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

internal val PikoSnackbarMaxWidth = 420.dp
private const val BRIEF_DURATION_MS = 3_500L
private const val ERROR_DURATION_MS = 4_500L
private const val ACTION_DURATION_MS = 5_500L
private const val HOVER_RESUME_GRACE_MS = 1_000L

@Immutable
data class PikoSnackbarVisuals(
    override val message: String,
    override val actionLabel: String? = null,
    override val withDismissAction: Boolean = actionLabel != null,
    val autoDismissMillis: Long = if (actionLabel != null) ACTION_DURATION_MS else BRIEF_DURATION_MS,
) : SnackbarVisuals {
    // Duration is owned by PikoSnackbarHost so pointer hover can pause auto-dismiss cleanly.
    override val duration: SnackbarDuration get() = SnackbarDuration.Indefinite
}

/**
 * 极简自动消失轻提示：无关闭按钮，新提示顶替旧提示，默认约 3.5 秒退场。
 * 仅用于无视觉锚点的离屏瞬时事件（如右键菜单复制、自动跳过片段等）。
 */
suspend fun SnackbarHostState.showBrief(message: String): SnackbarResult {
    currentSnackbarData?.dismiss()
    return showSnackbar(
        PikoSnackbarVisuals(
            message = message,
            actionLabel = null,
            withDismissAction = false,
            autoDismissMillis = BRIEF_DURATION_MS,
        ),
    )
}

/**
 * 带单一动作的克制提示（撤销、查看、重试、解析等）：
 * 新提示顶替旧提示，强制有限时长自动消失（默认约 5.5 秒），桌面端鼠标悬停时暂停计时。
 */
suspend fun SnackbarHostState.showAction(
    message: String,
    actionLabel: String,
    autoDismissMillis: Long = ACTION_DURATION_MS,
): SnackbarResult {
    currentSnackbarData?.dismiss()
    return showSnackbar(
        PikoSnackbarVisuals(
            message = message,
            actionLabel = actionLabel,
            withDismissAction = true,
            autoDismissMillis = autoDismissMillis,
        ),
    )
}

/**
 * 错误与受阻提示：新提示顶替旧提示，带操作时约 5.5 秒、纯文案时约 4.5 秒自动消失。
 */
suspend fun SnackbarHostState.showError(
    message: String,
    actionLabel: String? = null,
): SnackbarResult {
    currentSnackbarData?.dismiss()
    return showSnackbar(
        PikoSnackbarVisuals(
            message = message,
            actionLabel = actionLabel,
            withDismissAction = actionLabel != null,
            autoDismissMillis = if (actionLabel != null) ACTION_DURATION_MS else ERROR_DURATION_MS,
        ),
    )
}

/**
 * 全局统一的瞬态提示宿主：
 * 统一限制桌面紧凑宽度、圆角与水墨屏描边，并在鼠标悬停期间暂停自动消失计时。
 */
@Composable
fun PikoSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    busyMessage: String? = null,
) {
    val currentData = hostState.currentSnackbarData
    val accessibilityManager = LocalAccessibilityManager.current
    var hoveredData by remember { mutableStateOf<SnackbarData?>(null) }

    LaunchedEffect(currentData) {
        if (currentData == null) {
            hoveredData = null
            return@LaunchedEffect
        }
        val visuals = currentData.visuals as? PikoSnackbarVisuals ?: return@LaunchedEffect
        val baseMillis = visuals.autoDismissMillis
        if (baseMillis <= 0L) return@LaunchedEffect
        val totalMillis = accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = baseMillis,
            containsIcons = visuals.withDismissAction,
            containsText = true,
            containsControls = visuals.actionLabel != null || visuals.withDismissAction,
        ) ?: baseMillis

        var remainingMs = totalMillis
        while (remainingMs > 0L) {
            if (hoveredData === currentData) {
                snapshotFlow { hoveredData === currentData }.first { !it }
            }
            val started = TimeSource.Monotonic.markNow()
            val pausedByHover = withTimeoutOrNull(remainingMs) {
                snapshotFlow { hoveredData === currentData }.first { it }
                true
            } == true
            remainingMs = if (pausedByHover) {
                (remainingMs - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(HOVER_RESUME_GRACE_MS)
            } else {
                0L
            }
        }
        currentData.dismiss()
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PikoBusyPill(message = busyMessage)
        SnackbarHost(
            hostState = hostState,
        ) { data ->
            PikoSnackbarCard(
                message = data.visuals.message,
                actionLabel = data.visuals.actionLabel,
                onAction = if (data.visuals.actionLabel != null) data::performAction else null,
                onDismiss = if (data.visuals.withDismissAction) data::dismiss else null,
                modifier = Modifier
                    .padding(12.dp)
                    .onPointerHover { isHovered ->
                        if (isHovered) {
                            hoveredData = data
                        } else if (hoveredData === data) {
                            hoveredData = null
                        }
                    },
            )
        }
    }
}

/**
 * 与 [PikoSnackbarHost] 共享完全一致外观的提示条，供播放器续播提示等受控可见项复用。
 */
@Composable
fun PikoSnackbarCard(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.medium
    val eInk = LocalAppearance.current.isEInk
    if (eInk) {
        val isDarkSurface = MaterialTheme.colorScheme.surface.luminance() < 0.5f
        val containerColor = if (isDarkSurface) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White
        val contentColor = if (isDarkSurface) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black
        Surface(
            modifier = modifier.widthIn(max = PikoSnackbarMaxWidth),
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = 0.dp,
            border = BorderStroke(1.dp, contentColor),
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = if (onDismiss != null || actionLabel != null) 8.dp else 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f, fill = false).padding(vertical = 4.dp),
                )
                if (actionLabel != null && onAction != null) {
                    TextButton(
                        onClick = onAction,
                        colors = ButtonDefaults.textButtonColors(contentColor = contentColor),
                    ) {
                        Text(actionLabel)
                    }
                }
                if (onDismiss != null) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = tr("关闭", "Close", "閉じる", "닫기", "關閉"),
                            tint = contentColor,
                        )
                    }
                }
            }
        }
        return
    }
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    Snackbar(
        modifier = modifier
            .widthIn(max = PikoSnackbarMaxWidth)
            .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier),
        shape = shape,
        action = if (actionLabel != null && onAction != null) {
            {
                TextButton(
                    onClick = onAction,
                    colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
                ) {
                    Text(actionLabel)
                }
            }
        } else {
            null
        },
        dismissAction = if (onDismiss != null) {
            {
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = tr("关闭", "Close", "閉じる", "닫기", "關閉"),
                    )
                }
            }
        } else {
            null
        },
    ) {
        Text(message)
    }
}

/**
 * 极轻量的就地等待胶囊（用于获取下载直链、读取压缩包目录等 200ms~5s 短耗时请求）：
 * 不占用 [SnackbarHostState] 队列，也不使用 `Indefinite` 提示条，完成后自动退场。
 */
@Composable
fun PikoBusyPill(
    message: String?,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val reducedMotion = LocalPikoMotion.current.reduced
    val colors = MaterialTheme.colorScheme
    val eInk = LocalAppearance.current.isEInk
    val shape = MaterialTheme.shapes.extraLarge
    var lastMessage by remember { mutableStateOf("") }
    if (!message.isNullOrBlank()) {
        lastMessage = message
    }
    val containerColor: androidx.compose.ui.graphics.Color
    val contentColor: androidx.compose.ui.graphics.Color
    val borderColor: androidx.compose.ui.graphics.Color?
    if (eInk) {
        val isDarkSurface = colors.surface.luminance() < 0.5f
        containerColor = if (isDarkSurface) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White
        contentColor = if (isDarkSurface) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black
        borderColor = contentColor
    } else {
        containerColor = colors.surfaceContainerHigh
        contentColor = colors.onSurface
        borderColor = colors.islandBorderColor
    }
    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = if (reducedMotion) EnterTransition.None else fadeIn(motion.fastEffectsSpec()),
        exit = if (reducedMotion) ExitTransition.None else fadeOut(motion.fastEffectsSpec()),
        modifier = modifier,
    ) {
        Surface(
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = if (eInk || borderColor != null) 0.dp else 3.dp,
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .widthIn(max = PikoSnackbarMaxWidth)
                .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CompactProgressIndicator(size = 16.dp)
                Text(
                    text = lastMessage,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
