package dev.piko.ui.screens.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.piko.shared.i18n.tr
import dev.piko.ui.components.ActionMenuCustomization
import dev.piko.ui.components.DriveActionMenuKeys

private data class FileActionMenuOption(val key: String, val label: String)

private fun menuSection(key: String): Pair<String, String> = when (key) {
    DriveActionMenuKeys.DOWNLOAD,
    DriveActionMenuKeys.RENAME,
    DriveActionMenuKeys.SHARE,
    DriveActionMenuKeys.STAR,
    -> "quick" to tr("快捷操作", "Shortcuts", "ショートカット", "빠른 작업", "快速操作")

    DriveActionMenuKeys.EXTRACT,
    DriveActionMenuKeys.OPEN_DOCUMENT,
    DriveActionMenuKeys.OPEN_FOLDER,
    DriveActionMenuKeys.PLAY,
    DriveActionMenuKeys.VIEW_IMAGE,
    DriveActionMenuKeys.SHOW_IN_FILE_MANAGER,
    DriveActionMenuKeys.DOWNLOAD_QUALITY,
    DriveActionMenuKeys.DOWNLOAD_SEGMENT,
    DriveActionMenuKeys.COPY_DOWNLOAD_LINK,
    DriveActionMenuKeys.EXTERNAL_PLAYER,
    DriveActionMenuKeys.NEW_TAB,
    DriveActionMenuKeys.BROWSE_GALLERY,
    DriveActionMenuKeys.BROWSE_FEED,
    DriveActionMenuKeys.RESTORE,
    DriveActionMenuKeys.REVEAL_IN_DRIVE,
    -> "open" to tr("打开与获取", "Open & access", "開く・取得", "열기 및 가져오기", "開啟與取得")

    DriveActionMenuKeys.MOVE,
    DriveActionMenuKeys.COPY_TO,
    DriveActionMenuKeys.UNWRAP,
    DriveActionMenuKeys.MERGE_FOLDERS,
    DriveActionMenuKeys.NORMALIZE_NAMES,
    DriveActionMenuKeys.PIN,
    -> "organize" to tr("整理", "Organize", "整理", "정리", "整理")

    DriveActionMenuKeys.PROPERTIES -> "properties" to tr("属性", "Details", "プロパティ", "속성", "屬性")

    DriveActionMenuKeys.REMOVE_RECORD,
    DriveActionMenuKeys.TRASH,
    DriveActionMenuKeys.SYSTEM_TRASH,
    DriveActionMenuKeys.UNMOUNT,
    DriveActionMenuKeys.SKIP_IMPORT,
    DriveActionMenuKeys.REMOVE_FROM_ARCHIVE,
    DriveActionMenuKeys.DELETE_FOREVER,
    -> "danger" to tr("删除与移除", "Remove & delete", "削除と除去", "삭제 및 제거", "刪除與移除")

    else -> "manage" to tr("管理", "Manage", "管理", "관리", "管理")
}

private fun fileActionMenuOptions(): List<FileActionMenuOption> = listOf(
    FileActionMenuOption(DriveActionMenuKeys.DOWNLOAD, tr("下载到本机", "Download to device", "この端末にダウンロード", "기기에 다운로드", "下載至本機")),
    FileActionMenuOption(DriveActionMenuKeys.RENAME, tr("重命名", "Rename", "名前を変更", "이름 변경", "重新命名")),
    FileActionMenuOption(DriveActionMenuKeys.SHARE, tr("分享", "Share", "共有", "공유", "分享")),
    FileActionMenuOption(DriveActionMenuKeys.STAR, tr("星标", "Star", "スター", "별표", "星號")),
    FileActionMenuOption(DriveActionMenuKeys.TRASH, tr("移入回收站", "Move to trash", "ゴミ箱に移動", "휴지통으로 이동", "移至資源回收筒")),
    FileActionMenuOption(DriveActionMenuKeys.OPEN_DOCUMENT, tr("打开或阅读文件", "Open or read file", "ファイルを開く／読む", "파일 열기 또는 읽기", "開啟或閱讀檔案")),
    FileActionMenuOption(DriveActionMenuKeys.OPEN_FOLDER, tr("打开文件夹", "Open folder", "フォルダーを開く", "폴더 열기", "開啟資料夾")),
    FileActionMenuOption(DriveActionMenuKeys.PLAY, tr("播放", "Play", "再生", "재생", "播放")),
    FileActionMenuOption(DriveActionMenuKeys.VIEW_IMAGE, tr("查看图片", "View image", "画像を表示", "이미지 보기", "檢視圖片")),
    FileActionMenuOption(DriveActionMenuKeys.SHOW_IN_FILE_MANAGER, tr("在文件管理器中显示", "Show in file manager", "ファイルマネージャーで表示", "파일 관리자에서 표시", "在檔案管理員中顯示")),
    FileActionMenuOption(DriveActionMenuKeys.EXTRACT, tr("解压", "Extract", "解凍", "압축 해제", "解壓縮")),
    FileActionMenuOption(DriveActionMenuKeys.DOWNLOAD_QUALITY, tr("选择下载画质", "Choose download quality", "ダウンロード画質を選択", "다운로드 화질 선택", "選擇下載畫質")),
    FileActionMenuOption(DriveActionMenuKeys.DOWNLOAD_SEGMENT, tr("下载指定片段", "Download a selected segment", "指定区間をダウンロード", "선택한 구간 다운로드", "下載指定片段")),
    FileActionMenuOption(DriveActionMenuKeys.COPY_DOWNLOAD_LINK, tr("复制下载链接", "Copy download link", "ダウンロードリンクをコピー", "다운로드 링크 복사", "複製下載連結")),
    FileActionMenuOption(DriveActionMenuKeys.EXTERNAL_PLAYER, tr("用外部播放器打开", "Open in external player", "外部プレーヤーで開く", "외부 플레이어에서 열기", "使用外部播放器開啟")),
    FileActionMenuOption(DriveActionMenuKeys.NEW_TAB, tr("在新标签页打开", "Open in new tab", "新しいタブで開く", "새 탭에서 열기", "在新分頁開啟")),
    FileActionMenuOption(DriveActionMenuKeys.BROWSE_GALLERY, tr("在图库中浏览", "Browse in gallery", "ギャラリーで表示", "갤러리에서 보기", "在瀑布流瀏覽")),
    FileActionMenuOption(DriveActionMenuKeys.BROWSE_FEED, tr("在信息流中浏览", "Browse in feed", "フィードで表示", "피드에서 보기", "在資訊流瀏覽")),
    FileActionMenuOption(DriveActionMenuKeys.RESTORE, tr("恢复", "Restore", "復元", "복원", "還原")),
    FileActionMenuOption(DriveActionMenuKeys.REVEAL_IN_DRIVE, tr("在网盘中显示", "Show in drive", "ドライブで表示", "드라이브에서 보기", "在雲端硬碟中顯示")),
    FileActionMenuOption(DriveActionMenuKeys.MOVE, tr("移动到文件夹", "Move to folder", "フォルダーに移動", "폴더로 이동", "移動至資料夾")),
    FileActionMenuOption(DriveActionMenuKeys.COPY_TO, tr("复制到文件夹", "Copy to folder", "フォルダーにコピー", "폴더로 복사", "複製至資料夾")),
    FileActionMenuOption(DriveActionMenuKeys.UNWRAP, tr("拆开或铺开文件夹", "Unwrap or flatten folder", "フォルダーを展開／フラット化", "폴더 풀기 또는 평탄화", "拆開或鋪平資料夾")),
    FileActionMenuOption(DriveActionMenuKeys.MERGE_FOLDERS, tr("合并文件夹", "Merge folders", "フォルダーを統合", "폴더 병합", "合併資料夾")),
    FileActionMenuOption(DriveActionMenuKeys.NORMALIZE_NAMES, tr("规范命名", "Normalize names", "名前を整理", "이름 정리", "規範命名")),
    FileActionMenuOption(DriveActionMenuKeys.PIN, tr("固定到快速访问", "Pin to quick access", "クイックアクセスに固定", "빠른 액세스에 고정", "釘選至快速存取")),
    FileActionMenuOption(DriveActionMenuKeys.ARCHIVE, tr("归档", "Archive", "アーカイブ", "보관", "歸檔")),
    FileActionMenuOption(DriveActionMenuKeys.UNARCHIVE, tr("取消归档", "Undo archive", "アーカイブを解除", "보관 취소", "取消歸檔")),
    FileActionMenuOption(DriveActionMenuKeys.PREVIEW, tr("显示或隐藏预览", "Show or hide preview", "プレビューを表示／非表示", "미리 보기 표시 또는 숨기기", "顯示或隱藏預覽")),
    FileActionMenuOption(DriveActionMenuKeys.DUPLICATES, tr("查找重复项", "Find duplicates", "重複項目を検索", "중복 항목 찾기", "尋找重複項目")),
    FileActionMenuOption(DriveActionMenuKeys.SPACE_MAP, tr("查看空间分布", "View space usage", "ストレージ内訳を表示", "공간 분포 보기", "檢視空間分佈")),
    FileActionMenuOption(DriveActionMenuKeys.SOURCE_OPEN, tr("打开来源分享", "Open original share", "元の共有を開く", "원본 공유 열기", "開啟來源分享")),
    FileActionMenuOption(DriveActionMenuKeys.SOURCE_COPY, tr("复制来源链接", "Copy source link", "ソースリンクをコピー", "출처 링크 복사", "複製來源連結")),
    FileActionMenuOption(DriveActionMenuKeys.CUT, tr("剪切", "Cut", "切り取り", "잘라내기", "剪下")),
    FileActionMenuOption(DriveActionMenuKeys.CLIPBOARD_COPY, tr("复制到应用剪贴板", "Copy to Piko clipboard", "アプリ内クリップボードにコピー", "Piko 클립보드에 복사", "複製到應用程式剪貼簿")),
    FileActionMenuOption(DriveActionMenuKeys.PROPERTIES, tr("属性", "Properties", "プロパティ", "속성", "屬性")),
    FileActionMenuOption(DriveActionMenuKeys.REMOVE_RECORD, tr("移除记录", "Remove record", "記録を削除", "기록 삭제", "移除記錄")),
    FileActionMenuOption(DriveActionMenuKeys.SYSTEM_TRASH, tr("移入系统回收站", "Move to system trash", "システムのゴミ箱へ移動", "시스템 휴지통으로 이동", "移入系統資源回收筒")),
    FileActionMenuOption(DriveActionMenuKeys.UNMOUNT, tr("取消挂载", "Unmount", "マウント解除", "마운트 해제", "取消掛載")),
    FileActionMenuOption(DriveActionMenuKeys.SKIP_IMPORT, tr("不保存此项", "Do not save item", "この項目を保存しない", "이 항목 저장 안 함", "不儲存此項目")),
    FileActionMenuOption(DriveActionMenuKeys.REMOVE_FROM_ARCHIVE, tr("从归档移除", "Remove from archive", "アーカイブから削除", "보관에서 삭제", "從歸檔移除")),
    FileActionMenuOption(DriveActionMenuKeys.DELETE_FOREVER, tr("彻底删除", "Delete permanently", "完全に削除", "영구 삭제", "永久刪除")),
)

@Composable
internal fun FileActionMenuSettingsDialog(
    value: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = remember { fileActionMenuOptions() }
    val saved = remember(value) { ActionMenuCustomization.decode(value) }
    var current by remember(value) { mutableStateOf(saved) }
    val knownKeys = remember(options) { options.mapTo(mutableSetOf()) { it.key } }
    val order = (current.order.filter { it in knownKeys } + DriveActionMenuKeys.defaultOrder.filter { it in knownKeys && it !in current.order })
        .groupBy { menuSection(it).first }
        .values
        .flatten()
    val hidden = current.hidden.intersect(knownKeys)

    fun persist(nextOrder: List<String>? = null, nextHidden: Set<String> = hidden) {
        val updated = ActionMenuCustomization(nextOrder ?: current.order, nextHidden)
        current = updated
        onSave(updated.encode())
    }

    SettingsChoiceDialog(
        icon = Icons.AutoMirrored.Outlined.Sort,
        title = tr("文件与文件夹菜单", "File and folder menus", "ファイルとフォルダーのメニュー", "파일 및 폴더 메뉴", "檔案與資料夾選單"),
        description = tr(
            "使用上下箭头调整同组项目的顺序，关闭开关可隐藏项目。设置会应用于文件和文件夹操作菜单。",
            "Use the arrows to reorder actions within each group, or turn off a switch to hide one. These choices apply to file and folder menus.",
            "上下の矢印でグループ内の順番を変え、スイッチをオフにすると項目を非表示にできます。設定はファイルとフォルダーの操作メニューに反映されます。",
            "위아래 화살표로 그룹 안의 순서를 바꾸고 스위치를 끄면 작업을 숨깁니다. 설정은 파일 및 폴더 작업 메뉴에 적용됩니다.",
            "使用上下箭頭調整同組項目的順序，關閉開關即可隱藏項目。設定會套用至檔案與資料夾操作選單。",
        ),
        footer = tr(
            "当前不可用的操作仍会根据文件类型或权限隐藏。",
            "Actions unavailable for the selected item stay hidden based on file type and permissions.",
            "ファイルの種類や権限により使えない操作は、引き続き表示されません。",
            "파일 유형이나 권한상 사용할 수 없는 작업은 계속 표시되지 않습니다.",
            "目前無法使用的操作仍會依檔案類型或權限隱藏。",
        ),
        onDismiss = onDismiss,
        header = {
            SettingsRow(
                title = tr("恢复默认菜单", "Reset menu", "メニューを初期状態に戻す", "메뉴 기본값 복원", "還原預設選單"),
                trailing = {
                    SettingsRowButton(
                        label = tr("重置", "Reset", "リセット", "초기화", "重置"),
                        onClick = {
                            current = ActionMenuCustomization.Empty
                            onSave("")
                        },
                        primary = false,
                    )
                },
            )
        },
        options = {
            var lastSection: String? = null
            order.forEachIndexed { index, key ->
                val option = options.firstOrNull { it.key == key } ?: return@forEachIndexed
                val (section, sectionTitle) = menuSection(key)
                if (section != lastSection) {
                    Text(sectionTitle, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    lastSection = section
                }
                SettingsRow(
                    title = option.label,
                    supporting = if (key in hidden) tr("隐藏", "Hidden", "非表示", "숨김", "隱藏") else null,
                    trailing = {
                        IconButton(
                            onClick = {
                                val next = order.toMutableList()
                                val moved = next.removeAt(index)
                                next.add(index - 1, moved)
                                persist(nextOrder = next)
                            },
                            enabled = index > 0 && menuSection(order[index - 1]).first == section,
                        ) { Icon(Icons.Outlined.KeyboardArrowUp, contentDescription = tr("上移", "Move up", "上へ", "위로", "上移")) }
                        IconButton(
                            onClick = {
                                val next = order.toMutableList()
                                val moved = next.removeAt(index)
                                next.add(index + 1, moved)
                                persist(nextOrder = next)
                            },
                            enabled = index < order.lastIndex && menuSection(order[index + 1]).first == section,
                        ) { Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = tr("下移", "Move down", "下へ", "아래로", "下移")) }
                        Switch(
                            checked = key !in hidden,
                            onCheckedChange = { shown ->
                                val nextHidden = if (shown) hidden - key else hidden + key
                                persist(nextHidden = nextHidden)
                            },
                        )
                    },
                )
            }
        },
    )
}
