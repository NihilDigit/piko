/*
 * fork:Telegram 挂载入口 —— 「选择来源 → 填写连接信息 → 登记频道」的界面流程。
 * 只在 Android 平台入口处替换「选择文件夹」回调，共享模块的页面与 ViewModel 保持上游原样。
 */
package dev.piko.fork.telegram

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 返回一个「打开挂载来源选择」的动作，语义与上游 `rememberLocalFolderLauncher` 一致。
 *
 * @param onPicked 用户确认频道后回调：挂载根与展示名字。
 * @param onDeviceFolder 用户选择「本设备文件夹」时回调，交给上游原有的文件夹选择器。
 */
@Composable fun rememberForkMountEntry(
    onPicked: (String, String) -> Unit,
    onDeviceFolder: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { TelegramGatewaySettings(context) }
    val gateway = remember(settings) { TelegramGatewayClient(settings) }
    val state = remember { ForkMountState() }

    DisposableEffect(gateway) {
        onDispose { gateway.close() }
    }

    if (state.chooserVisible) {
        SourceChooserDialog(
            onDeviceFolder = {
                state.chooserVisible = false
                onDeviceFolder()
            },
            onTelegram = {
                state.chooserVisible = false
                val config = settings.load()
                state.baseUrl = config.baseUrl
                state.token = config.token
                state.error = null
                state.visible = true
            },
            onDismiss = { state.chooserVisible = false },
        )
    }

    if (state.visible) {
        TelegramConfigDialog(
            state = state,
            onConfirm = { submitMount(gateway, state, scope, onPicked) },
            onDismiss = { if (!state.busy) state.visible = false },
        )
    }

    return { state.chooserVisible = true }
}

/** 把「提交」从界面里拆出来，避免回调里再套回调；失败只更新提示，不关对话框。 */
private fun submitMount(
    gateway: TelegramGatewayClient,
    state: ForkMountState,
    scope: CoroutineScope,
    onPicked: (String, String) -> Unit,
) {
    scope.launch {
        registerChannel(gateway, state) { root, title ->
            state.visible = false
            onPicked(root, title)
        }
    }
}

/** 取消、校验与提交集中在这里，界面只负责展示状态。 */
private suspend fun registerChannel(
    gateway: TelegramGatewayClient,
    state: ForkMountState,
    onRegistered: (root: String, title: String) -> Unit,
) {
    if (state.busy) return
    // 空频道直接给提示，而不是静默什么都不做，否则用户会以为点击没生效。
    if (state.channel.isBlank()) {
        state.error = tr("请填写频道", "Enter a channel", "チャンネルを入力してください", "채널을 입력하세요", "請填寫頻道")
        return
    }
    state.busy = true
    state.error = null
    try {
        gateway.saveConfig(TelegramGatewayConfig(state.baseUrl, state.token))
        val info = gateway.addMount(state.channel)
        onRegistered(TelegramMountKey.rootOf(info.channelId), info.title)
    } catch (error: Exception) {
        state.error = error.message ?: tr("连接失败", "Connection failed", "接続に失敗しました", "연결 실패", "連線失敗")
    } finally {
        state.busy = false
    }
}

/** 目录选择对话框之外再加一层来源选择；两个入口互斥，选完即关闭。 */
@Composable
private fun SourceChooserDialog(
    onDeviceFolder: () -> Unit,
    onTelegram: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("选择挂载来源", "Choose a source", "マウント元を選択", "마운트 소스 선택", "選擇掛載來源")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDeviceFolder, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("本设备文件夹", "On this device", "この端末のフォルダー", "이 기기의 폴더", "本裝置資料夾"))
                }
                TextButton(onClick = onTelegram, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("Telegram 频道", "Telegram channel", "Telegram チャンネル", "Telegram 채널", "Telegram 頻道"))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
            }
        },
    )
}

/** 连接信息表单；字段复用同一状态，重新打开时保留上次输入。 */
@Composable
private fun TelegramConfigDialog(
    state: ForkMountState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(tr("连接 Telegram 频道", "Connect a Telegram channel", "Telegram チャンネルに接続", "Telegram 채널 연결", "連接 Telegram 頻道"))
        },
        text = { TelegramFormFields(state) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !state.busy) {
                if (state.busy) {
                    Text(tr("连接中…", "Connecting…", "接続中…", "연결 중…", "連線中…"))
                } else {
                    Text(tr("连接并挂载", "Connect and mount", "接続してマウント", "연결 후 마운트", "連接並掛載"))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.busy) {
                Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
            }
        },
    )
}

/** 表单本体：网关地址、访问令牌、频道，以及上一次请求的错误提示。 */
@Composable
private fun TelegramFormFields(state: ForkMountState) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            tr(
                "需要已经在网关侧运行 Telegram 频道服务，这里只负责连接与展示。",
                "Requires the gateway service running with your Telegram account.",
                "Telegram チャンネルサービスがゲートウェイ上で動作している必要があります。",
                "게이트웨이에서 Telegram 채널 서비스가 실행 중이어야 합니다.",
                "需要已在閘道端執行 Telegram 頻道服務。",
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = state.baseUrl,
            onValueChange = { state.baseUrl = it.trim() },
            label = { Text(tr("网关地址", "Gateway URL", "ゲートウェイ URL", "게이트웨이 URL", "閘道位址")) },
            placeholder = { Text("https://your-gateway.example") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = state.token,
            onValueChange = { state.token = it.trim() },
            label = { Text(tr("访问令牌", "Access token", "アクセストークン", "액세스 토큰", "存取權杖")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
        )
        OutlinedTextField(
            value = state.channel,
            onValueChange = { state.channel = it.trim() },
            label = { Text(tr("频道", "Channel", "チャンネル", "채널", "頻道")) },
            placeholder = { Text("@channel_name 或频道 id") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        state.error?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 表单状态；对话框打开期间由 remember 持有，关闭后丢弃。 */
private class ForkMountState {
    var chooserVisible by mutableStateOf(false)
    var visible by mutableStateOf(false)
    var baseUrl by mutableStateOf("")
    var token by mutableStateOf("")
    var channel by mutableStateOf("")
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}
