@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.piko.ui.ios

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitViewController
import dev.piko.ui.NativeHomeNavigation
import dev.piko.ui.navigation.MainTab
import platform.UIKit.UIViewController
import platform.Foundation.NSUserDefaults
import dev.piko.ui.screens.settings.GlassPreferences

interface IosHomeActions {
    fun activate(index: Int)
}

interface IosHomeFactory {
    fun createBar(actions: IosHomeActions): UIViewController
    fun renderBar(view: UIViewController, selected: Int, files: String, transfers: String, profile: String, badge: String)
}

object IosHomeBridge {
    private const val offKey = "PikoNativeTabsOff"
    private val defaults get() = NSUserDefaults.standardUserDefaults
    private var supported by mutableStateOf(false)
    private var enabled by mutableStateOf(!defaults.boolForKey(offKey))

    internal val preferences: GlassPreferences?
        get() = if (!supported) null else GlassPreferences(
            enabled, renderer != null,
            onEnabled = { enabled = it; defaults.setBool(!it, forKey = offKey) },
        )

    internal val activeRenderer get() = renderer.takeIf { enabled }

    internal var renderer by mutableStateOf<NativeHomeNavigation?>(null)
        private set

    fun registerFactory(factory: IosHomeFactory?) {
        supported = true
        renderer = factory?.let(::IosHomeRenderer)
    }
}

private val tabs = listOf(MainTab.FILES, MainTab.TRANSFERS, MainTab.SETTINGS)

private class IosHomeRenderer(private val host: IosHomeFactory) : NativeHomeNavigation {
    @Composable
    override fun Bar(modifier: Modifier, selected: MainTab, badge: String, onClick: (MainTab) -> Unit) {
        val latest = rememberUpdatedState(onClick)
        val labels = tabs.map { it.title }
        UIKitViewController(
            modifier = modifier,
            factory = {
                host.createBar(object : IosHomeActions {
                    override fun activate(index: Int) {
                        tabs.getOrNull(index)?.let(latest.value)
                    }
                })
            },
            update = { view ->
                host.renderBar(view, tabs.indexOf(selected), labels[0], labels[1], labels[2], badge)
            },
            properties = UIKitInteropProperties(
                placedAsOverlay = true,
                isNativeAccessibilityEnabled = true,
                interactionMode = UIKitInteropInteractionMode.NonCooperative,
            ),
        )
    }
}
