package dev.piko.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.subtitle.OnlineSubtitleLanguagePref
import dev.piko.shared.media.subtitle.OnlineSubtitlePrefs

internal fun onlineSubtitlePrefsSummary(prefs: OnlineSubtitlePrefs): String {
    val sources = buildList {
        if (prefs.xunleiEnabled) add(tr("迅雷", "Xunlei", "Xunlei", "Xunlei", "迅雷"))
        if (prefs.subtitleCatEnabled) add("SubtitleCat")
    }
    val itemSep = tr("、", ", ", "、", ", ", "、")
    val clauseSep = tr("，", ", ", "、", ", ", "，")
    val sourcesText = if (sources.isEmpty()) {
        tr("未启用任何字幕源", "All sources disabled", "ソース無効", "모든 소스 꺼짐", "未啟用任何字幕來源")
    } else {
        sources.joinToString(itemSep)
    }
    val langText = when (prefs.preferredChinese) {
        OnlineSubtitleLanguagePref.AUTO -> tr("自动简繁", "Auto Chinese", "中国語自動", "중국어 자동", "自動簡繁")
        OnlineSubtitleLanguagePref.SIMPLIFIED -> tr("优先简体", "Simplified", "簡体字優先", "간체 우선", "優先簡體")
        OnlineSubtitleLanguagePref.TRADITIONAL -> tr("优先繁体", "Traditional", "繁体字優先", "번체 우선", "優先繁體")
    }
    return "$sourcesText$clauseSep$langText"
}

@Composable
internal fun OnlineSubtitleSettingsDialog(
    current: OnlineSubtitlePrefs,
    onSave: (OnlineSubtitlePrefs) -> Unit,
    onDismiss: () -> Unit,
) {
    var xunleiEnabled by remember(current) { mutableStateOf(current.xunleiEnabled) }
    var subtitleCatEnabled by remember(current) { mutableStateOf(current.subtitleCatEnabled) }
    var preferredChinese by remember(current) { mutableStateOf(current.preferredChinese) }
    var subtitleCatMaxDetails by remember(current) { mutableIntStateOf(current.subtitleCatMaxDetails) }
    var requestTimeoutMillis by remember(current) { mutableLongStateOf(current.requestTimeoutMillis) }

    SettingsInputDialog(
        icon = Icons.Outlined.Subtitles,
        title = tr("在线字幕搜索", "Online subtitle search", "オンライン字幕検索", "온라인 자막 검색", "線上字幕搜尋"),
        description = tr(
            "配置播放器的在线字幕源开关、简繁中文排序偏好与探测超时。",
            "Configure subtitle provider toggles, Chinese script preference, and probe limits for the player.",
            "プレーヤーのオンライン字幕ソース、中国語の簡体字と繁体字の優先設定、タイムアウトを設定します。",
            "플레이어의 온라인 자막 소스, 중국어 간체/번체 선호 및 시간 제한을 설정합니다.",
            "設定播放器的線上字幕來源開關、簡繁中文排序偏好與探測逾時。",
        ),
        onSave = {
            onSave(
                current.copy(
                    xunleiEnabled = xunleiEnabled,
                    subtitleCatEnabled = subtitleCatEnabled,
                    preferredChinese = preferredChinese,
                    subtitleCatMaxDetails = subtitleCatMaxDetails,
                    requestTimeoutMillis = requestTimeoutMillis,
                ).sanitize(),
            )
            onDismiss()
        },
        saveEnabled = true,
        onDismiss = onDismiss,
    ) {
        DialogToggleRow(
            title = tr("迅雷字幕接口", "Xunlei subtitle source", "Xunlei 字幕ソース", "Xunlei 자막 소스", "迅雷字幕介面"),
            supporting = tr("支持 GCID 与番号双维度匹配，响应最快", "Fastest source with GCID and catalog code matching", "GCIDと品番の両方で照合する高速ソース", "GCID 및 품번 매칭을 지원하는 빠른 소스", "支援 GCID 與番號雙維度比對，回應最快"),
            checked = xunleiEnabled,
            onCheckedChange = { xunleiEnabled = it },
        )
        DialogToggleRow(
            title = "SubtitleCat",
            supporting = tr("覆盖更全的补充字幕源（受风控限制时自动降级）", "Broad fallback source (degrades quietly if rate-limited)", "幅広い補助ソース（制限時は自動でフォールバック）", "폭넓은 보조 소스 (제한 시 자동 저하)", "涵蓋更全的補充字幕來源（受風控限制時自動降級）"),
            checked = subtitleCatEnabled,
            onCheckedChange = { subtitleCatEnabled = it },
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
            Text(
                text = tr("简繁中文偏好", "Chinese script preference", "中国語表記の優先設定", "중국어 문자 선호", "簡繁中文偏好"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SettingsSegmentedChoice(
                options = OnlineSubtitleLanguagePref.entries,
                selected = preferredChinese,
                label = { pref ->
                    when (pref) {
                        OnlineSubtitleLanguagePref.AUTO -> tr("自动", "Auto", "自動", "자동", "自動")
                        OnlineSubtitleLanguagePref.SIMPLIFIED -> tr("简体", "Simplified", "簡体字", "간체", "簡體")
                        OnlineSubtitleLanguagePref.TRADITIONAL -> tr("繁体", "Traditional", "繁体字", "번체", "繁體")
                    }
                },
                onSelect = { preferredChinese = it },
                fill = true,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
            Text(
                text = tr("SubtitleCat 详情探测上限", "SubtitleCat detail probe limit", "SubtitleCat 詳細取得上限", "SubtitleCat 상세 조회 한도", "SubtitleCat 詳情探測上限"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val probeChoices = listOf(3, 6, 10)
            val nearestProbe = probeChoices.minBy { kotlin.math.abs(it - subtitleCatMaxDetails) }
            SettingsSegmentedChoice(
                options = probeChoices,
                selected = nearestProbe,
                label = { count -> tr("${count} 条", "$count items", "${count}件", "${count}개", "${count} 條") },
                onSelect = { subtitleCatMaxDetails = it },
                fill = true,
                enabled = subtitleCatEnabled,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
            Text(
                text = tr("单源请求超时", "Provider timeout", "タイムアウト", "요청 시간 제한", "單來源請求逾時"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val timeoutChoices = listOf(8_000L, 12_000L, 20_000L)
            val nearestTimeout = timeoutChoices.minBy { kotlin.math.abs(it - requestTimeoutMillis) }
            SettingsSegmentedChoice(
                options = timeoutChoices,
                selected = nearestTimeout,
                label = { ms -> "${ms / 1_000L}s" },
                onSelect = { requestTimeoutMillis = it },
                fill = true,
            )
        }
    }
}

@Composable
private fun DialogToggleRow(
    title: String,
    supporting: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
