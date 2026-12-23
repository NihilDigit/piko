package dev.piko.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import dev.piko.ui.navigation.MainTab

/** Only a renderer. Navigation and reselection live in PikoMainScaffold. */
internal interface NativeHomeNavigation {
    @Composable
    fun Bar(modifier: Modifier, selected: MainTab, badge: String, onClick: (MainTab) -> Unit)
}

internal val LocalNativeHomeNavigation = staticCompositionLocalOf<NativeHomeNavigation?> { null }

internal fun nativeHomeFits(width: Float, height: Float, fontScale: Float): Boolean =
    width >= 300f && width < 600f && height > width && height >= 480f && fontScale <= 1.3f

internal fun transferBadge(count: Int, selected: Boolean): String = when {
    selected || count <= 0 -> ""
    count > 99 -> "99+"
    else -> count.toString()
}

internal fun showNativeHomeBar(onHome: Boolean, selecting: Boolean, fullScreen: Boolean, imeBottom: Int) =
    onHome && !selecting && !fullScreen && imeBottom == 0
