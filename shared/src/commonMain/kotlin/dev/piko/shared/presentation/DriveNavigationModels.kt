package dev.piko.shared.presentation

import dev.piko.shared.data.DriveLibrary
import dev.piko.shared.data.AccountDriveLocation
import dev.piko.shared.i18n.tr

import dev.piko.shared.data.FolderIndex
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.library

private val ROOT_BREADCRUMB_NAMES = setOf("", "我的网盘", "我的雲端硬碟", "我的網盤", "My drive", "マイドライブ", "내 드라이브")

/** Localize synthetic locations while preserving actual folder names and navigation identity. */
val PikoPathBreadcrumb.localizedName: String
    get() = DriveLibrary.of(id)?.title ?: if (id.isEmpty() && name in ROOT_BREADCRUMB_NAMES) {
        tr("我的网盘", "My drive", "マイドライブ", "내 드라이브", "我的雲端硬碟")
    } else name

data class NavigationEntryToken(
    val id: Long,
    val tabId: Long,
    val enteredStack: List<PikoPathBreadcrumb>,
)

data class DriveTab(
    val id: Long,
    val stack: List<PikoPathBreadcrumb>,
    val history: FolderHistory = FolderHistory(),
    val pinId: String? = null,
    val note: String = "",
) {
    val isPinned: Boolean get() = pinId != null
    val title: String get() = stack.lastOrNull()?.localizedName.orEmpty()
    val displayTitle: String get() = note.ifBlank { title }
    val session: DriveLibrary? get() = stack.library?.takeIf { it.isSession }?.takeUnless { library ->
        if (library != DriveLibrary.ACCOUNTS || stack.size < 3) false
        else {
            val accountFolder = stack[1].id
            AccountDriveLocation.accountOf(accountFolder)?.let { accountFolder == AccountDriveLocation.accountFolderId(it) } == true
        }
    }
}

/** 历史记录的是去过的位置，后退不同于返回父目录；末尾是距离当前最近的一步。 */
data class FolderHistory(
    val back: List<List<PikoPathBreadcrumb>> = emptyList(),
    val forward: List<List<PikoPathBreadcrumb>> = emptyList(),
) {
    val canGoBack: Boolean get() = back.isNotEmpty()
    val canGoForward: Boolean get() = forward.isNotEmpty()

    fun visited(previous: List<PikoPathBreadcrumb>) =
        FolderHistory(back = (back + listOf(previous)).takeLast(LIMIT), forward = emptyList())

    internal fun resolved(index: FolderIndex): FolderHistory {
        val next = FolderHistory(back.map(index::resolve), forward.map(index::resolve))
        return if (next == this) this else next
    }

    companion object {
        const val LIMIT = 50
    }
}
