package dev.piko.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.ui.LocalPikoServices

/** Account switching lives beside Drive search so it is available without a separate navigation destination. */
@Composable
fun AccountSwitcherMenu(modifier: Modifier = Modifier) {
    val services = LocalPikoServices.current
    val accounts by services.clientManager.accounts.collectAsStateWithLifecycle()
    val client by services.clientManager.currentClient.collectAsStateWithLifecycle()
    val expiredAccounts by services.clientManager.expiredAccounts.collectAsStateWithLifecycle()
    val showUsage by services.preferences.showStorageUsagePieInAccountMenuFlow.collectAsStateWithLifecycle(initialValue = true)
    val liveQuota by services.driveRepository.quotaFlow.collectAsStateWithLifecycle()
    val currentAccount = client?.account
    val currentSaved = currentAccount?.let(accounts::find)
    val quota = liveQuota?.quota?.takeIf { it.limitBytes > 0 }
        ?: currentSaved?.quota?.quota?.takeIf { it.limitBytes > 0 }
    val usageFraction = quota?.let { (it.usageBytes.toFloat() / it.limitBytes.toFloat()).coerceIn(0f, 1f) }
        ?: currentSaved?.takeIf { it.limitBytes > 0 }
            ?.let { (it.usageBytes.toFloat() / it.limitBytes.toFloat()).coerceIn(0f, 1f) }
    var expanded by remember { mutableStateOf(false) }
    val switchLabel = tr("アカウントを切り替え", "Switch account", "アカウントを切り替え", "계정 전환", "切換帳號")

    Box(modifier) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(switchLabel) } },
            state = rememberTooltipState(),
        ) {
            IconButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.semantics { contentDescription = switchLabel },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showUsage) StorageUsagePie(usageFraction)
                    AccountMark(currentSaved?.displayName, currentSaved?.avatarUrl, size = 24.dp)
                }
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            accounts.accounts.forEach { saved ->
                DropdownMenuItem(
                    text = { Text(saved.displayName, maxLines = 1) },
                    leadingIcon = { AccountMark(saved.displayName, saved.avatarUrl, size = 24.dp) },
                    trailingIcon = if (saved.account == currentAccount) {
                        { Icon(Icons.Outlined.Check, contentDescription = tr("現在のアカウント", "Current account", "現在のアカウント", "현재 계정", "目前帳號")) }
                    } else null,
                    onClick = {
                        expanded = false
                        when {
                            saved.account == currentAccount -> Unit
                            saved.account in expiredAccounts -> services.clientManager.beginAddingAccount(saved.account)
                            else -> services.openDriveAccount(saved.account)
                        }
                    },
                )
            }
            if (accounts.accounts.isNotEmpty()) HorizontalDivider()
            DropdownMenuItem(
                text = { Text(tr("アカウントを追加", "Add account", "アカウントを追加", "계정 추가", "新增帳號")) },
                leadingIcon = { Icon(Icons.Outlined.PersonAdd, contentDescription = null) },
                onClick = {
                    expanded = false
                    services.clientManager.beginAddingAccount()
                },
            )
        }
    }
}

@Composable
private fun AccountMark(name: String?, avatarUrl: String?, size: androidx.compose.ui.unit.Dp) {
    if (!avatarUrl.isNullOrBlank()) {
        AsyncImage(
            model = avatarUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape),
        )
        return
    }
    if (name == null) {
        Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.size(size))
        return
    }
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

@Composable
private fun StorageUsagePie(fraction: Float?) {
    val colors = MaterialTheme.colorScheme
    val label = fraction?.let { value ->
        val percent = (value * 100).toInt()
        tr("容量使用率 $percent%", "Storage used $percent%", "容量使用率 $percent%", "저장 공간 사용률 $percent%", "容量使用率 $percent%")
    } ?: tr("容量使用率を読み込み中", "Storage usage loading", "容量使用率を読み込み中", "저장 공간 사용량 불러오는 중", "容量使用率載入中")
    Canvas(Modifier.size(20.dp).semantics { contentDescription = label }) {
        val radius = size.minDimension / 2f
        drawCircle(colors.onSurfaceVariant.copy(alpha = 0.2f), radius)
        fraction?.let { value ->
            if (value > 0f) drawArc(
                color = if (value >= 0.95f) colors.error else colors.primary,
                startAngle = -90f,
                sweepAngle = value * 360f,
                useCenter = true,
            )
        }
        drawCircle(colors.surface, radius * 0.42f)
    }
}
