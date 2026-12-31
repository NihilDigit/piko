package dev.piko.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize

/**
 * 面板、右键菜单与工具栏「更多」里的一项操作。怎么摆由 [layoutActions] 统一决定：[destructive] 默认单独成组垫底、用错误色，
 * 其余按 [tier] 分档、按 [group] 分组。设备设置可将标记的危险操作提到快捷行。
 */
class SheetAction(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
    val destructive: Boolean = false,
    val group: ActionGroup = ActionGroup.Default,
    /** 几选一里的一项（视图）：true 是眼下这一项，菜单里打勾；null 不是这类项。 */
    val checked: Boolean? = null,
    /**
     * 按下或指针移到这一项上时调用，点下去之前先做准备（例如提前查画质）。可能调用多次，要能重入。
     * 面板里的操作要等面板收起才执行，按下到执行之间有三四百毫秒，菜单里还有悬停的时间。
     */
    val onPrepare: (() -> Unit)? = null,
    val tier: ActionTier = ActionTier.Standard,
    /** 图标行里写在图标下的字。面板的图标行一格只有四分之一宽，长标签放不下，例如「下载到本地」写「下载」。 */
    val shortLabel: String = label,
    /** 图标上挂小圆点（[PendingBadge]）：这一项收着没做完的东西。眼下只有主操作的按钮与 FAB 画它。 */
    val pending: Boolean = false,
    val role: SheetActionRole = SheetActionRole.Default,
    /** This destructive action can join the quick row when the user opts in. */
    val promoteToQuickWhenEnabled: Boolean = false,
    /** Keep this quick action immediately before a promoted destructive action. */
    val quickAnchorForPromotedDestructive: Boolean = false,
    /** Stable key used by the file and folder action menu customization. */
    val menuCustomizationKey: String? = null,
)

enum class SheetActionRole { Default, Stop }

/** 一项操作摆在哪一档。只在项数多到要分档时起作用，见 [layoutActions]。 */
enum class ActionTier {
    /** 顶上一排图标，最常用的几样。 */
    Quick,

    /** 常驻的列表。 */
    Standard,
}

/**
 * 同组的排在一起，组与组之间画分隔。只认同组与否，按先出现的先排，不按这里声明的先后。
 * 条目操作用打开、整理、管理三组；网格空白处与工具栏收起的项各用各的。
 */
enum class ActionGroup {
    Default,

    /** 拿到内容的方式：打开、下载、分享、解压、恢复。 */
    Open,

    /** 改它在网盘里的样子与位置：星标、改名、移动、复制、固定。 */
    Organize,

    /** 用得少的：预览遮蔽、归档，以及桌面右键菜单里的查重与来源链接。 */
    Manage,
    View,

    /** 海报墙与图库的卡片大小，紧跟在视图之后另成一组。 */
    ViewSize,
    Refresh,
    Create,
    Edit,
    Select,
    Sort,
    Filter,

    /** 「属性」，自成一组，排在危险项之前。 */
    Properties,
}

/** [layoutActions] 的结果。各档为空即不画，各组按先出现的先排。 */
class ActionLayout(
    val quick: List<SheetAction>,
    val sections: List<List<SheetAction>>,
    val properties: List<SheetAction>,
    val danger: List<SheetAction>,
)

/** Stable keys shared by file and folder action menus and their settings. */
object DriveActionMenuKeys {
    const val DOWNLOAD = "download"
    const val RENAME = "rename"
    const val SHARE = "share"
    const val STAR = "star"
    const val EXTRACT = "extract"
    const val OPEN_DOCUMENT = "openDocument"
    const val OPEN_FOLDER = "openFolder"
    const val PLAY = "play"
    const val VIEW_IMAGE = "viewImage"
    const val SHOW_IN_FILE_MANAGER = "showInFileManager"
    const val DOWNLOAD_QUALITY = "downloadQuality"
    const val DOWNLOAD_SEGMENT = "downloadSegment"
    const val COPY_DOWNLOAD_LINK = "copyDownloadLink"
    const val EXTERNAL_PLAYER = "externalPlayer"
    const val NEW_TAB = "newTab"
    const val BROWSE_GALLERY = "browseGallery"
    const val BROWSE_FEED = "browseFeed"
    const val RESTORE = "restore"
    const val REVEAL_IN_DRIVE = "revealInDrive"
    const val MOVE = "move"
    const val COPY_TO = "copyTo"
    const val UNWRAP = "unwrap"
    const val MERGE_FOLDERS = "mergeFolders"
    const val NORMALIZE_NAMES = "normalizeNames"
    const val PIN = "pin"
    const val ARCHIVE = "archive"
    const val UNARCHIVE = "unarchive"
    const val PREVIEW = "preview"
    const val DUPLICATES = "duplicates"
    const val SPACE_MAP = "spaceMap"
    const val SOURCE_OPEN = "sourceOpen"
    const val SOURCE_COPY = "sourceCopy"
    const val CUT = "cut"
    const val CLIPBOARD_COPY = "clipboardCopy"
    const val PROPERTIES = "properties"
    const val REMOVE_RECORD = "removeRecord"
    const val TRASH = "trash"
    const val SYSTEM_TRASH = "systemTrash"
    const val UNMOUNT = "unmount"
    const val SKIP_IMPORT = "skipImport"
    const val REMOVE_FROM_ARCHIVE = "removeFromArchive"
    const val DELETE_FOREVER = "deleteForever"

    val defaultOrder = listOf(
        DOWNLOAD, RENAME, SHARE, STAR,
        EXTRACT, OPEN_DOCUMENT, OPEN_FOLDER, PLAY, VIEW_IMAGE, SHOW_IN_FILE_MANAGER,
        DOWNLOAD_QUALITY, DOWNLOAD_SEGMENT, COPY_DOWNLOAD_LINK, EXTERNAL_PLAYER, NEW_TAB,
        BROWSE_GALLERY, BROWSE_FEED, RESTORE, REVEAL_IN_DRIVE,
        MOVE, COPY_TO, UNWRAP, MERGE_FOLDERS, NORMALIZE_NAMES, PIN,
        ARCHIVE, UNARCHIVE, PREVIEW, DUPLICATES, SPACE_MAP, SOURCE_OPEN, SOURCE_COPY, CUT, CLIPBOARD_COPY,
        PROPERTIES, REMOVE_RECORD, TRASH, SYSTEM_TRASH, UNMOUNT, SKIP_IMPORT, REMOVE_FROM_ARCHIVE, DELETE_FOREVER,
    )
}

/** Device-local ordering and visibility choices for file and folder actions. */
data class ActionMenuCustomization(
    val order: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
) {
    fun encode(): String = if (order.isEmpty() && hidden.isEmpty()) "" else "${order.joinToString(",")}|${hidden.sorted().joinToString(",")}"

    companion object {
        val Empty = ActionMenuCustomization()

        fun decode(value: String): ActionMenuCustomization {
            if (value.isBlank()) return Empty
            val parts = value.split('|', limit = 2)
            return ActionMenuCustomization(
                order = parts.getOrNull(0).orEmpty().split(',').filter(String::isNotBlank),
                hidden = parts.getOrNull(1).orEmpty().split(',').filter(String::isNotBlank).toSet(),
            )
        }
    }
}

/**
 * 面板与右键菜单共用的排法。危险项默认垫底、「属性」在它之前，各自成组；启用 [promoteDestructiveToQuick] 时，
 * 仅将已标记的危险项提到快捷行。其余分两档：
 * 非危险项（连同「属性」）不超过 [FlatLimit] 项时不分档，全部平铺，几项还要找图标行只是添步骤；
 * 否则 [ActionTier.Quick] 的进图标行，至多 [quickLimit] 个，多出的回到列表。
 * 图标行的上限分开：面板一格是图标加短标签，手机上只够四格；菜单是纯图标，桌面网盘的一排照 Win11 有五个，见 [MenuQuickLimit]。
 *
 * 面板保留全部可用操作，超出一屏时滚动；图标行容量只影响排列，不裁掉业务能力。
 */
fun layoutActions(
    actions: List<SheetAction>,
    quickLimit: Int = QuickLimit,
    promoteDestructiveToQuick: Boolean = false,
    customization: ActionMenuCustomization = ActionMenuCustomization.Empty,
): ActionLayout {
    val visible = actions.filterNot { action -> action.menuCustomizationKey?.let(customization.hidden::contains) == true }
    val ordered = reorderCustomizableActions(visible, customization.order)
    val (danger, safe) = ordered.partition { it.destructive }
    val promoted = if (promoteDestructiveToQuick) danger.filter { it.promoteToQuickWhenEnabled }.take(1).take(quickLimit.coerceAtLeast(0)) else emptyList()
    val remainingDanger = danger.filterNot { it in promoted }
    val (properties, rest) = safe.partition { it.group == ActionGroup.Properties }
    if (promoted.isEmpty() && safe.size <= FlatLimit) return ActionLayout(emptyList(), sectionsOf(rest), properties, remainingDanger)
    val quickActions = rest.filter { it.tier == ActionTier.Quick }
    val anchor = quickActions.firstOrNull { it.quickAnchorForPromotedDestructive && promoted.isNotEmpty() && quickLimit > promoted.size }
    val quickCapacity = (quickLimit - promoted.size).coerceAtLeast(0)
    val selectedQuick = quickActions.take(quickCapacity).let { selected ->
        if (anchor != null && anchor !in selected && selected.isNotEmpty()) selected.dropLast(1) + anchor else selected
    }
    val quick = if (anchor == null || anchor !in selectedQuick) {
        selectedQuick + promoted
    } else {
        val anchorIndex = selectedQuick.indexOf(anchor)
        selectedQuick.take(anchorIndex + 1) + promoted + selectedQuick.drop(anchorIndex + 1)
    }
    val standard = rest.filter { it !in quick }
    return ActionLayout(quick, sectionsOf(standard), properties, remainingDanger)
}

private fun reorderCustomizableActions(actions: List<SheetAction>, order: List<String>): List<SheetAction> {
    if (order.isEmpty()) return actions
    val rank = order.withIndex().associate { it.value to it.index }
    val customized = actions.filter { it.menuCustomizationKey != null }
        .sortedBy { action -> action.menuCustomizationKey?.let(rank::get) ?: Int.MAX_VALUE }
        .iterator()
    return actions.map { action -> if (action.menuCustomizationKey == null) action else customized.next() }
}

private fun sectionsOf(actions: List<SheetAction>): List<List<SheetAction>> = actions.groupBy { it.group }.values.toList()

const val FlatLimit = 6
const val QuickLimit = 4
const val MenuQuickLimit = 4

/** 在 [action] 上按下或指针移入时调用 [SheetAction.onPrepare]。不消费事件，点击照常；零协程节点实现。 */
fun Modifier.prepareOnPointer(action: SheetAction): Modifier {
    val prepare = action.onPrepare ?: return this
    return this then PrepareOnPointerElement(prepare)
}

private class PrepareOnPointerElement(
    private val onPrepare: () -> Unit,
) : ModifierNodeElement<PrepareOnPointerNode>() {
    override fun create(): PrepareOnPointerNode = PrepareOnPointerNode(onPrepare)

    override fun update(node: PrepareOnPointerNode) {
        node.onPrepare = onPrepare
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "prepareOnPointer"
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is PrepareOnPointerElement && onPrepare == other.onPrepare)

    override fun hashCode(): Int = onPrepare.hashCode()
}

private class PrepareOnPointerNode(
    var onPrepare: () -> Unit,
) : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) {
        if (pass != PointerEventPass.Initial) return
        if (pointerEvent.type == PointerEventType.Press || pointerEvent.type == PointerEventType.Enter) {
            onPrepare()
        }
    }

    override fun onCancelPointerInput() = Unit
}
