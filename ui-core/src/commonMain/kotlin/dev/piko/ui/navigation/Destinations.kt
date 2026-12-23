package dev.piko.ui.navigation

import dev.piko.shared.i18n.tr

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Navigation destinations modeling application screens.
 *
 * Implements [NavKey] to support Navigation 3 back stack persistence
 * across configuration changes and process death.
 *
 * Documentation References:
 * - Android Navigation 3: android-docs-mirror/pages/guide/navigation/navigation-3/basics.md
 * - Android Navigation 3 State: android-docs-mirror/pages/guide/navigation/navigation-3/save-state.md
 *   "Every key in the back stack must implement the NavKey interface and be marked @Serializable."
 */
sealed interface Screen : NavKey {
    /** 返回栈的栈底：导航栏与三个根页面。其余页面压在它上面，连同导航栏一起盖住。 */
    @Serializable
    data object Home : Screen

    @Serializable
    data object Settings : Screen

    /** 设置的下一级，压在设置上面。 */
    @Serializable
    data object WebDav : Screen

    @Serializable
    data object PlayerCustomization : Screen

    @Serializable
    data object DriveAppearanceCustomization : Screen

    @Serializable
    data object MyShares : Screen

    @Serializable
    data class SpaceMap(
        val rootFolderId: String = "",
        val rootFolderName: String = "",
    ) : Screen

    @Serializable
    data object OperationHistory : Screen

    @Serializable
    data class Library(val libraryId: String) : Screen

    @Serializable
    data object MediaLibrary : Screen

    @Serializable
    data class VideoPlayer(
        val fileId: String,
        val fileName: String,
        val localPath: String? = null,
        /** 从这里开播，不查续播记录。 */
        val startMillis: Long? = null,
    ) : Screen

    @Serializable
    data class DocumentReader(
        val fileId: String,
        val fileName: String,
        val parentFolderId: String? = null,
        val localPath: String? = null,
        val sizeBytes: Long = 0L,
    ) : Screen

    @Serializable
    data class HtmlViewer(
        val fileId: String,
        val fileName: String,
        val parentFolderId: String? = null,
        val localPath: String? = null,
    ) : Screen
}

enum class MainTab(private val titleText: () -> String) {
    FILES({ tr("文件", "Files", "ファイル", "파일", "檔案") }),
    TRANSFERS({ tr("任务", "Tasks", "タスク", "작업", "任務") }),
    SETTINGS({ tr("我的", "Me", "マイページ", "내 정보", "我的") }),
;

    val title: String get() = titleText()
}
