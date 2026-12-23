package dev.piko.ui.screens.auth

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.piko.data.auth.AppLanguage
import dev.piko.shared.i18n.tr
import dev.piko.shared.net.ProxyMode
import dev.piko.shared.net.ProxySetting
import dev.piko.shared.state.BrowserAuthState
import dev.piko.shared.state.DeviceAuthMode
import dev.piko.shared.state.LoginAccountMode
import dev.piko.shared.state.LoginState
import dev.piko.shared.state.PhoneRegions
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.adaptive.WidthClass
import dev.piko.ui.adaptive.currentWidthClass
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.InlineLoadingIndicator
import dev.piko.ui.components.IslandTabBarHeight
import dev.piko.ui.components.PikoBrandIcons
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDropdownMenu
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.menuItemShape
import dev.piko.ui.i18n.stringResource
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.LocalWindowCaption
import dev.piko.ui.platform.rememberCaptionSlot
import dev.piko.ui.platform.windowDragArea
import dev.piko.ui.resources.*
import dev.piko.ui.screens.settings.ProxySettingsDialog
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.frame
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.islandSurface
import dev.piko.ui.theme.tabular
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val PIKPAK_SIGN_UP_URL = "https://mypikpak.com/drive/login"
private const val PIKO_GITHUB_URL = "https://github.com/NihilDigit/piko"

/**
 * 登录页。整页一块，表单居中限宽，品牌是表单顶上的图标。
 *
 * 同时支持通过系统默认浏览器完成第一方 Google 登录（设备授权流 + `/drive/qr-login` 确认）与账号密码登录。
 * 因某个账号失效才来到这里时，按上次登录方式提示续期，且绝不将内部键 `pikpak:<sub>` 填入输入框。
 */
@Composable
fun LoginScreen(
    onCancel: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val clientManager = LocalPikoServices.current.clientManager
    val preferences = LocalPikoServices.current.preferences
    val state = remember {
        LoginState(clientManager, scope, if (onCancel != null) clientManager.addingPrefill else clientManager.expiredPrefill)
    }
    DisposableEffect(state) {
        onDispose { state.cancelGoogleLogin() }
    }
    val initialSnapshot = remember(preferences) { preferences.currentSnapshot }
    val proxySetting by preferences.proxySettingFlow.collectAsState(initialSnapshot.proxySetting)
    val appLanguage by preferences.appLanguageFlow.collectAsState(initialSnapshot.appLanguage)
    var showProxyDialog by remember { mutableStateOf(false) }
    val allowWelcome = onCancel == null && state.reauthContext == null
    val splitWide = allowWelcome && currentWidthClass() == WidthClass.Expanded
    var showWelcome by remember(allowWelcome) {
        mutableStateOf(allowWelcome && state.browserAuth is BrowserAuthState.Idle)
    }
    LaunchedEffect(state.browserAuth) {
        if (state.browserAuth !is BrowserAuthState.Idle) showWelcome = false
    }
    val handleBack: (() -> Unit)? = when {
        state.browserAuth is BrowserAuthState.AwaitingConfirmation -> state::cancelGoogleLogin
        !splitWide && !showWelcome && allowWelcome -> {
            { showWelcome = true }
        }
        onCancel != null -> {
            {
                state.cancelGoogleLogin()
                onCancel()
            }
        }
        else -> null
    }
    if (handleBack != null) BackHandler(onBack = handleBack)

    val windowCaption = LocalWindowCaption.current
    windowCaption?.Host()
    val caption = rememberCaptionSlot()
    val colors = MaterialTheme.colorScheme
    val platform = LocalPikoPlatform.current
    val expressive = remember { MotionScheme.expressive() }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.surface,
    ) {
        Column(Modifier.fillMaxSize()) {
            if (windowCaption != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().then(caption.modifier).height(IslandTabBarHeight),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.weight(1f).fillMaxHeight().windowDragArea())
                    caption.buttons?.invoke()
                }
            }
            // 统一极简顶栏：左侧按需显示返回/取消，右侧收拢语言与代理入口
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (windowCaption == null) {
                            Modifier.windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                            )
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    !splitWide && !showWelcome && allowWelcome && state.browserAuth !is BrowserAuthState.AwaitingConfirmation -> {
                        TooltipIconButton(
                            icon = Icons.AutoMirrored.Outlined.ArrowBack,
                            label = tr("返回", "Back", "戻る", "뒤로", "返回"),
                            onClick = { showWelcome = true },
                            enabled = !state.isBusy,
                        )
                    }
                    onCancel != null -> {
                        TooltipIconButton(
                            icon = Icons.Outlined.Close,
                            label = tr("取消", "Cancel", "キャンセル", "취소", "取消"),
                            onClick = {
                                state.cancelGoogleLogin()
                                onCancel()
                            },
                            enabled = !state.isLoggingIn,
                        )
                    }
                    else -> Spacer(Modifier.width(4.dp))
                }
                Spacer(Modifier.weight(1f))
                LanguageQuickPill(
                    current = appLanguage,
                    enabled = !state.isLoggingIn,
                    onSelect = { lang -> scope.launch { preferences.setAppLanguage(lang) } },
                )
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = { showProxyDialog = true },
                    enabled = !state.isLoggingIn,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Outlined.Public, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (proxySetting.mode == ProxyMode.SYSTEM) {
                            tr("网络代理", "Proxy", "プロキシ", "프록시", "網路代理")
                        } else {
                            proxySetting.summary()
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val bodyInsetModifier = if (windowCaption == null) Modifier.navigationBarsPadding() else Modifier
            if (splitWide) {
                LoginWideSplitContent(
                    state = state,
                    modifier = Modifier.weight(1f).fillMaxWidth().then(bodyInsetModifier),
                )
            } else {
                AnimatedContent(
                    targetState = showWelcome,
                    modifier = Modifier.weight(1f).fillMaxWidth().then(bodyInsetModifier),
                    transitionSpec = {
                        val forward = !targetState
                        val slideIn = slideInHorizontally(expressive.defaultSpatialSpec()) { w -> if (forward) w / 6 else -w / 6 }
                        val slideOut = slideOutHorizontally(expressive.defaultSpatialSpec()) { w -> if (forward) -w / 6 else w / 6 }
                        (slideIn + fadeIn(expressive.fastEffectsSpec())) togetherWith
                            (slideOut + fadeOut(expressive.fastEffectsSpec()))
                    },
                    label = "login-onboarding-step",
                ) { welcoming ->
                    if (welcoming) {
                        LoginWelcomeStep(
                            onGetStarted = { showWelcome = false },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        LoginForm(
                            state = state,
                            adding = onCancel != null,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }

    if (showProxyDialog) {
        ProxySettingsDialog(
            current = proxySetting,
            onSave = { setting ->
                showProxyDialog = false
                scope.launch { preferences.saveProxySetting(setting) }
            },
            onDismiss = { showProxyDialog = false },
        )
    }
}

/**
 * 宽屏一屏合一开场：
 * 0..1.6s 品牌动画在纯画布中央聚焦演完吸能与 Bang!，随后标题落定停顿半拍；
 * 停顿后舞台沿 Material Emphasized 无回弹曲线平稳左移，右侧登录表单预组合就绪并同步滑入淡现。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LoginWideSplitContent(
    state: LoginState,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val reduced = LocalPikoMotion.current.reduced
    val expressive = remember { MotionScheme.expressive() }
    val emphasizedEasing = remember { CubicBezierEasing(0.2f, 0f, 0f, 1f) }

    var bangTriggered by remember(reduced) {
        mutableStateOf(reduced || state.browserAuth !is BrowserAuthState.Idle)
    }
    LaunchedEffect(state.browserAuth) {
        if (state.browserAuth !is BrowserAuthState.Idle) bangTriggered = true
    }

    val copyAlpha = remember(reduced) { Animatable(if (bangTriggered) 1f else 0f) }
    val copySlide = remember(reduced) { Animatable(if (bangTriggered) 0f else 1f) }
    val splitProgress = remember(reduced) { Animatable(if (bangTriggered) 1f else 0f) }
    val formSlide = remember(reduced) { Animatable(if (bangTriggered) 1f else 0f) }
    val formAlpha = remember(reduced) { Animatable(if (bangTriggered) 1f else 0f) }

    LaunchedEffect(bangTriggered, reduced) {
        if (!bangTriggered) return@LaunchedEffect
        if (reduced) {
            copyAlpha.snapTo(1f)
            copySlide.snapTo(0f)
            splitProgress.snapTo(1f)
            formSlide.snapTo(1f)
            formAlpha.snapTo(1f)
            return@LaunchedEffect
        }
        // 第一拍：在中央完整承接 Bang! 与品牌标题落定
        delay(120)
        launch { copyAlpha.animateTo(1f, expressive.defaultEffectsSpec()) }
        launch { copySlide.animateTo(0f, tween(380, easing = emphasizedEasing)) }
        // 留出视觉停顿让用户看清居中主视觉，再统一分栏
        delay(440)
        launch { splitProgress.animateTo(1f, tween(560, easing = emphasizedEasing)) }
        delay(60)
        launch { formSlide.animateTo(1f, tween(540, easing = emphasizedEasing)) }
        launch { formAlpha.animateTo(1f, tween(380, easing = LinearOutSlowInEasing)) }
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = 1020.dp)
                .fillMaxSize()
                .padding(horizontal = 36.dp, vertical = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val gap = 48.dp
            val totalW = maxWidth
            val stageW = ((totalW - gap) * 0.50f).coerceAtLeast(0.dp)
            val formW = (totalW - stageW - gap).coerceAtLeast(0.dp)
            val centerShiftDp = (totalW - stageW) / 2f

            // 左侧品牌舞台：直接悬浮于主画布之上，无底色卡片
            Column(
                modifier = Modifier
                    .width(stageW)
                    .fillMaxHeight()
                    .graphicsLayer {
                        translationX = (1f - splitProgress.value) * centerShiftDp.toPx()
                    }
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                PikoOnboardingCanvas(
                    modifier = Modifier
                        .widthIn(max = 420.dp)
                        .fillMaxWidth(),
                    onBang = { bangTriggered = true },
                )
                Spacer(Modifier.height(16.dp))
                Column(
                    modifier = Modifier
                        .widthIn(max = 380.dp)
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = copyAlpha.value
                            translationY = copySlide.value * 14.dp.toPx()
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Piko",
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = tr(
                            "优雅、易用、高性能的 PikPak 客户端",
                            "An elegant, easy-to-use, high-performance PikPak client",
                            "洗練された、使いやすく高速な PikPak クライアント",
                            "세련되고 사용하기 쉬우며 고성능인 PikPak 클라이언트",
                            "優雅、易用、高效能的 PikPak 用戶端",
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // 右侧无卡片登录表单：预组合避免分栏瞬间掉帧，随舞台左移同步滑入淡现
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(formW)
                    .fillMaxHeight()
                    .graphicsLayer {
                        alpha = formAlpha.value
                        translationX = (1f - formSlide.value) * 32.dp.toPx()
                    },
            ) {
                LoginForm(
                    state = state,
                    adding = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LoginWelcomeStep(
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val compact = currentWidthClass() == WidthClass.Compact
    val reduced = LocalPikoMotion.current.reduced
    val expressive = remember { MotionScheme.expressive() }

    // 顺序编排：先看画布演完（投文件 -> 憋劲 -> Bang!），再依次浮现「标题 + Slogan」与「开始使用」
    var bangTriggered by remember(reduced) { mutableStateOf(reduced) }
    val copyAlpha = remember(reduced) { Animatable(if (reduced) 1f else 0f) }
    val copySlide = remember(reduced) { Animatable(if (reduced) 0f else 1f) }
    val ctaAlpha = remember(reduced) { Animatable(if (reduced) 1f else 0f) }
    val ctaSlide = remember(reduced) { Animatable(if (reduced) 0f else 1f) }

    LaunchedEffect(bangTriggered, reduced) {
        if (!bangTriggered || reduced) return@LaunchedEffect
        delay(170)
        launch { copyAlpha.animateTo(1f, expressive.defaultEffectsSpec()) }
        launch { copySlide.animateTo(0f, expressive.defaultSpatialSpec()) }
        delay(140)
        launch { ctaAlpha.animateTo(1f, expressive.defaultEffectsSpec()) }
        launch { ctaSlide.animateTo(0f, expressive.defaultSpatialSpec()) }
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = if (compact) 420.dp else 660.dp)
                .fillMaxWidth()
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            PikoOnboardingCanvas(
                modifier = Modifier
                    .widthIn(max = if (compact) 380.dp else 620.dp)
                    .fillMaxWidth(),
                onBang = { bangTriggered = true },
            )
            Spacer(Modifier.height(20.dp))
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        alpha = copyAlpha.value
                        translationY = copySlide.value * 18.dp.toPx()
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Piko",
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = tr(
                        "优雅、易用、高性能的 PikPak 客户端",
                        "An elegant, easy-to-use, high-performance PikPak client",
                        "洗練された、使いやすく高速な PikPak クライアント",
                        "세련되고 사용하기 쉬우며 고성능인 PikPak 클라이언트",
                        "優雅、易用、高效能的 PikPak 用戶端",
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(32.dp))
            Button(
                onClick = onGetStarted,
                modifier = (if (compact) {
                    Modifier.fillMaxWidth()
                } else {
                    Modifier.widthIn(min = 220.dp)
                })
                    .height(ButtonDefaults.MediumContainerHeight)
                    .graphicsLayer {
                        alpha = ctaAlpha.value
                        translationY = ctaSlide.value * 16.dp.toPx()
                        val s = 0.94f + 0.06f * (1f - ctaSlide.value).coerceIn(0f, 1.05f)
                        scaleX = s
                        scaleY = s
                    },
                contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(tr("开始使用", "Get started", "はじめる", "시작하기", "開始使用"))
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LanguageQuickPill(
    current: AppLanguage,
    enabled: Boolean,
    onSelect: (AppLanguage) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val systemLabel = tr("跟随系统", "System", "システムに従う", "시스템 설정", "跟隨系統")
    val currentLabel = if (current == AppLanguage.SYSTEM) systemLabel else current.nativeLabel
    Box {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled,
            shapes = ButtonDefaults.shapes(),
        ) {
            Icon(Icons.Outlined.Language, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(currentLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(2.dp))
            Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        PikoDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val languages = AppLanguage.entries
            languages.forEachIndexed { index, language ->
                val selected = language == current
                val label = if (language == AppLanguage.SYSTEM) systemLabel else language.nativeLabel
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Unspecified,
                        )
                    },
                    trailingContent = if (selected) ({
                        Icon(
                            Icons.Outlined.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }) else null,
                    shape = menuItemShape(index, languages.size),
                    onClick = {
                        expanded = false
                        onSelect(language)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LoginForm(
    state: LoginState,
    adding: Boolean,
    modifier: Modifier = Modifier,
) {
    val platform = LocalPikoPlatform.current
    var passwordVisible by remember { mutableStateOf(false) }
    var showDialCodeDialog by remember { mutableStateOf(false) }
    val passwordFocus = remember { FocusRequester() }
    val passwordField = rememberTextFieldState(state.password)
    LaunchedEffect(passwordField) {
        snapshotFlow { passwordField.text.toString() }.collect(state::updatePassword)
    }
    val browserAuth = state.browserAuth
    val isBusy = state.isBusy
    val errorMessage = state.errorMessage
    val reauthContext = state.reauthContext
    LaunchedEffect(Unit) { if (state.needsPasswordOnly) passwordFocus.requestFocus() }
    LaunchedEffect(isBusy) { if (isBusy) showDialCodeDialog = false }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(modifier = Modifier.widthIn(max = FormMaxWidth).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start,
            ) {
                Text(
                    text = when {
                        reauthContext != null -> tr("重新登录", "Sign in again", "再ログイン", "다시 로그인", "重新登入")
                        adding -> tr("添加账号", "Add account", "アカウントを追加", "계정 추가", "新增帳號")
                        else -> tr("登录", "Sign in", "ログイン", "로그인", "登入")
                    },
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when {
                        reauthContext != null -> tr(
                            "目标账号：${reauthContext.displayName}",
                            "Account: ${reauthContext.displayName}",
                            "対象アカウント：${reauthContext.displayName}",
                            "대상 계정: ${reauthContext.displayName}",
                            "目標帳號：${reauthContext.displayName}",
                        )
                        adding -> tr(
                            "当前账号保持登录，可随时切换",
                            "Your current account stays signed in and can be switched anytime",
                            "現在のアカウントはログイン状態のまま、いつでも切り替えられます",
                            "현재 계정의 로그인은 유지되며 언제든 전환할 수 있습니다",
                            "目前帳號將保持登入，可隨時切換",
                        )
                        else -> tr(
                            "使用 PikPak 账号",
                            "Use your PikPak account",
                            "PikPakアカウントでログイン",
                            "PikPak 계정으로 로그인",
                            "使用 PikPak 帳號",
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Start,
                )
            }
            if (reauthContext != null && browserAuth is BrowserAuthState.Idle) {
                TextButton(
                    onClick = state::clearReauthTarget,
                    enabled = !isBusy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text(
                        tr(
                            "换用其他账号登录",
                            "Sign in with a different account",
                            "別のアカウントでログイン",
                            "다른 계정으로 로그인",
                            "換用其他帳號登入",
                        ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Spacer(Modifier.height(8.dp))
            } else {
                Spacer(Modifier.height(24.dp))
            }

            if (browserAuth is BrowserAuthState.AwaitingConfirmation && browserAuth.mode == DeviceAuthMode.GOOGLE) {
                GoogleConfirmationCard(
                    waiting = browserAuth,
                    errorMessage = errorMessage,
                    onOpenBrowser = { state.openBrowser(platform::openUrl) },
                    onCopyLink = {
                        platform.copyToClipboard(
                            label = "PikPak Google Sign-In",
                            text = browserAuth.googleAuthUrl,
                        )
                    },
                    onCancel = state::cancelGoogleLogin,
                )
            } else {
                val accountModes = remember {
                    listOf(LoginAccountMode.EMAIL, LoginAccountMode.PHONE, LoginAccountMode.QR_CODE)
                }
                val toggleColors = ToggleButtonDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    accountModes.forEachIndexed { index, mode ->
                        ToggleButton(
                            checked = state.accountMode == mode,
                            onCheckedChange = { state.selectAccountMode(mode) },
                            enabled = !isBusy,
                            shapes = connectedToggleShapes(index, accountModes.size),
                            colors = toggleColors,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = when (mode) {
                                    LoginAccountMode.EMAIL -> tr("邮箱", "Email", "メール", "이메일", "信箱")
                                    LoginAccountMode.PHONE -> tr("手机号", "Phone", "電話番号", "전화번호", "手機號碼")
                                    LoginAccountMode.QR_CODE -> tr("扫码", "QR code", "QRコード", "QR 코드", "掃碼")
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))

                when (state.accountMode) {
                    LoginAccountMode.QR_CODE -> {
                        QrLoginInlinePanel(
                            browserAuth = browserAuth,
                            errorMessage = errorMessage,
                            onRefresh = state::refreshQrLogin,
                            onCopyLink = { url ->
                                platform.copyToClipboard(
                                    label = "PikPak QR Sign-In",
                                    text = url,
                                )
                            },
                        )
                    }
                    LoginAccountMode.EMAIL -> {
                        OutlinedTextField(
                            value = state.account,
                            onValueChange = state::updateAccount,
                            label = { Text(stringResource(Res.string.text_email_or_username)) },
                            leadingIcon = { Icon(Icons.Outlined.Person, contentDescription = null) },
                            singleLine = true,
                            enabled = !isBusy,
                            isError = errorMessage != null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentType = ContentType.Username + ContentType.EmailAddress },
                            shape = MaterialTheme.shapes.largeIncreased,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                        )
                    }
                    LoginAccountMode.PHONE -> {
                        val contentAlpha = if (isBusy) 0.38f else 1f
                        OutlinedTextField(
                            value = state.phoneNumber,
                            onValueChange = state::updatePhoneNumber,
                            label = { Text(tr("手机号码", "Phone number", "電話番号", "휴대폰 번호", "手機號碼")) },
                            leadingIcon = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 6.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .heightIn(min = 38.dp)
                                            .clip(MaterialTheme.shapes.medium)
                                            .clickable(
                                                enabled = !isBusy,
                                                role = Role.Button,
                                                onClickLabel = tr(
                                                    "选择国家或地区区号",
                                                    "Select country or region code",
                                                    "国、地域コードを選択",
                                                    "국가/지역 번호 선택",
                                                    "選擇國家或地區區碼",
                                                ),
                                            ) { showDialCodeDialog = true }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = "+${state.dialCode}",
                                            style = MaterialTheme.typography.titleSmall.tabular,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                                            maxLines = 1,
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Icon(
                                            imageVector = Icons.Outlined.ArrowDropDown,
                                            contentDescription = tr("选择区号", "Select country code", "国番号を選択", "국가 번호 선택", "選擇區碼"),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Box(
                                        Modifier
                                            .width(1.dp)
                                            .height(22.dp)
                                            .background(MaterialTheme.colorScheme.outlineVariant),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                }
                            },
                            trailingIcon = if (state.phoneNumber.isNotEmpty() && !isBusy) {
                                {
                                    IconButton(onClick = { state.updatePhoneNumber("") }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = tr("清除", "Clear", "クリア", "지우기", "清除"),
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                            singleLine = true,
                            enabled = !isBusy,
                            isError = errorMessage != null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentType = ContentType.PhoneNumber + ContentType.Username },
                            shape = MaterialTheme.shapes.largeIncreased,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
                        )
                    }
                }
                if (state.accountMode != LoginAccountMode.QR_CODE) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedSecureTextField(
                        state = passwordField,
                        label = { Text(stringResource(Res.string.text_password)) },
                        leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    imageVector = if (passwordVisible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                                    contentDescription = if (passwordVisible) tr("隐藏密码", "Hide password", "パスワードを隠す", "비밀번호 숨기기", "隱藏密碼") else tr("显示密码", "Show password", "パスワードを表示", "비밀번호 표시", "顯示密碼"),
                                )
                            }
                        },
                        textObfuscationMode = when {
                            passwordVisible -> TextObfuscationMode.Visible
                            platform.revealsLastTypedPassword -> TextObfuscationMode.RevealLastTyped
                            else -> TextObfuscationMode.Hidden
                        },
                        enabled = !isBusy,
                        isError = errorMessage != null,
                        supportingText = errorMessage?.let { msg -> { Text(msg) } },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(passwordFocus)
                            .semantics { contentType = ContentType.Password },
                        shape = MaterialTheme.shapes.largeIncreased,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        onKeyboardAction = { state.login() },
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = state::login,
                        enabled = state.canSubmit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ButtonDefaults.MediumContainerHeight),
                        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        if (state.isLoggingIn) {
                            InlineLoadingIndicator(color = LocalContentColor.current)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(Res.string.text_signing_in))
                        } else {
                            Text(stringResource(Res.string.text_sign_in))
                        }
                    }
                }

                Spacer(Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = tr("或", "or", "または", "또는", "或"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
                }
                Spacer(Modifier.height(16.dp))

                val startingGoogle = (browserAuth as? BrowserAuthState.Starting)?.mode == DeviceAuthMode.GOOGLE
                OutlinedButton(
                    onClick = state::startGoogleLogin,
                    enabled = !isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ButtonDefaults.MediumContainerHeight),
                    contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    if (startingGoogle) {
                        InlineLoadingIndicator(color = LocalContentColor.current)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            tr(
                                "正在请求授权码…",
                                "Requesting sign-in code…",
                                "認証コードをリクエスト中…",
                                "인증 코드 요청 중…",
                                "正在請求授權碼…",
                            ),
                        )
                    } else {
                        Icon(
                            imageVector = PikoBrandIcons.Google,
                            contentDescription = null,
                            tint = Color.Unspecified,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            tr(
                                "使用 Google 继续",
                                "Continue with Google",
                                "Google で続行",
                                "Google로 계속하기",
                                "使用 Google 繼續",
                            ),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                TextButton(
                    onClick = { platform.openUrl(PIKPAK_SIGN_UP_URL) },
                    enabled = !isBusy,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(
                        tr(
                            "注册账号",
                            "Create an account",
                            "アカウントを作成",
                            "계정 만들기",
                            "註冊帳號",
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            Surface(
                onClick = { platform.openUrl(PIKO_GITHUB_URL) },
                enabled = !isBusy,
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = tr(
                            "Piko 是开源第三方客户端，与 PikPak 官方无关",
                            "Piko is an open-source third-party client, not affiliated with PikPak",
                            "Piko はオープンソースの非公式クライアントであり、PikPak 公式とは関係ありません",
                            "Piko는 오픈소스 비공식 클라이언트로, PikPak 공식 서비스와 무관합니다",
                            "Piko 是開源第三方用戶端，與 PikPak 官方無關",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }

    if (showDialCodeDialog) {
        DialCodePickerDialog(
            currentDialCode = state.dialCode,
            onSelect = { code ->
                state.updateDialCode(code)
                showDialCodeDialog = false
            },
            onDismiss = { showDialCodeDialog = false },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DialCodePickerDialog(
    currentDialCode: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query) { PhoneRegions.filter(query) }
    val customCode = remember(query, filtered) {
        PhoneRegions.customDialCodeCandidate(query)?.takeUnless { candidate ->
            filtered.any { it.dialCode == candidate }
        }
    }
    val showCurrentCustom = query.isBlank() && PhoneRegions.all.none { it.dialCode == currentDialCode }

    PikoDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Public, contentDescription = null) },
        title = {
            Text(
                tr(
                    "选择国家或地区区号",
                    "Select country or region code",
                    "国、地域コードを選択",
                    "국가/지역 번호 선택",
                    "選擇國家或地區區碼",
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = tr("清除", "Clear", "クリア", "지우기", "清除"),
                                )
                            }
                        }
                    } else {
                        null
                    },
                    placeholder = {
                        Text(
                            text = tr(
                                "搜索地区或输入区号（如 31）",
                                "Search region or enter code (e.g. 31)",
                                "地域を検索または番号を入力（例: 31）",
                                "지역 검색 또는 번호 입력 (예: 31)",
                                "搜尋地區或輸入區碼（如 31）",
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    shape = MaterialTheme.shapes.largeIncreased,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            val target = when {
                                filtered.size == 1 && customCode == null -> filtered.single().dialCode
                                filtered.isEmpty() && customCode != null -> customCode
                                else -> null
                            }
                            if (target != null) onSelect(target)
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .verticalScroll(rememberScrollState())
                        .selectableGroup(),
                ) {
                    if (showCurrentCustom) {
                        DialCodeOptionRow(
                            label = tr(
                                "当前区号 +$currentDialCode",
                                "Current code +$currentDialCode",
                                "現在の国番号 +$currentDialCode",
                                "현재 국가 번호 +$currentDialCode",
                                "目前區碼 +$currentDialCode",
                            ),
                            dialCode = currentDialCode,
                            selected = true,
                            onClick = { onSelect(currentDialCode) },
                        )
                    }
                    filtered.forEach { region ->
                        DialCodeOptionRow(
                            label = region.localizedName,
                            dialCode = region.dialCode,
                            selected = region.dialCode == currentDialCode,
                            onClick = { onSelect(region.dialCode) },
                        )
                    }
                    if (customCode != null) {
                        DialCodeOptionRow(
                            label = tr(
                                "使用区号 +$customCode",
                                "Use dial code +$customCode",
                                "国番号 +$customCode を使用",
                                "국가 번호 +$customCode 사용",
                                "使用區碼 +$customCode",
                            ),
                            dialCode = customCode,
                            selected = customCode == currentDialCode,
                            onClick = { onSelect(customCode) },
                        )
                    }
                    if (filtered.isEmpty() && customCode == null && !showCurrentCustom) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = tr(
                                    "没有匹配的地区；可直接输入 1~4 位国际区号",
                                    "No matching region. Enter a 1–4 digit dial code.",
                                    "一致する地域がありません。1〜4桁の国番号を入力できます",
                                    "일치하는 지역이 없습니다. 1~4자리 국가 번호를 직접 입력할 수 있습니다",
                                    "沒有符合的地區；可直接輸入 1~4 位國際區碼",
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.common_close))
            }
        },
    )
}

@Composable
private fun DialCodeOptionRow(
    label: String,
    dialCode: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.medium)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "+$dialCode",
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GoogleConfirmationCard(
    waiting: BrowserAuthState.AwaitingConfirmation,
    errorMessage: String?,
    onOpenBrowser: () -> Unit,
    onCopyLink: () -> Unit,
    onCancel: () -> Unit,
) {
    var remainingSeconds by remember(waiting.txId) {
        mutableLongStateOf((waiting.expiresAtEpochSec - Clock.System.now().epochSeconds).coerceAtLeast(0L))
    }
    var linkCopied by remember(waiting.txId) { mutableStateOf(false) }
    LaunchedEffect(waiting.txId) {
        while (true) {
            val left = (waiting.expiresAtEpochSec - Clock.System.now().epochSeconds).coerceAtLeast(0L)
            remainingSeconds = left
            if (left <= 0L) break
            delay(1_000L)
        }
    }
    LaunchedEffect(linkCopied) {
        if (linkCopied) {
            delay(2_000L)
            linkCopied = false
        }
    }

    val mins = (remainingSeconds / 60L).toString().padStart(2, '0')
    val secs = (remainingSeconds % 60L).toString().padStart(2, '0')

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PikoBrandIcons.Google,
                    contentDescription = null,
                    tint = Color.Unspecified,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = tr(
                        "请在浏览器中确认登录",
                        "Confirm sign-in in your browser",
                        "ブラウザでログインを確認してください",
                        "브라우저에서 로그인을 확인해 주세요",
                        "請在瀏覽器中確認登入",
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (waiting.browserOpened) {
                    tr(
                        "已在浏览器打开登录页，确认授权后将自动完成登录。",
                        "Sign-in page opened in your browser. Piko will finish signing in once you confirm.",
                        "ブラウザでログインページを開きました。承認すると自動でログインが完了します。",
                        "브라우저에서 로그인 페이지를 열었습니다. 승인하면 자동으로 로그인이 완료됩니다.",
                        "已在瀏覽器開啟登入頁，確認授權後將自動完成登入。",
                    )
                } else {
                    tr(
                        "打开浏览器登录 Google 账号，并在 PikPak 页面确认授权。",
                        "Open your browser to sign in with Google, then confirm on the PikPak page.",
                        "ブラウザで Google アカウントにログインし、PikPak の画面で承認してください。",
                        "브라우저에서 Google 계정으로 로그인한 뒤 PikPak 페이지에서 승인해 주세요.",
                        "開啟瀏覽器登入 Google 帳號，並在 PikPak 頁面確認授權。",
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            if (waiting.userCode.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = tr("设备验证码", "Verification code", "確認コード", "인증 코드", "裝置驗證碼"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = waiting.userCode,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactProgressIndicator(size = 18.dp)
                Text(
                    text = tr(
                        "等待确认，剩余 $mins:$secs",
                        "Waiting for confirmation ($mins:$secs left)",
                        "確認待機中（残り $mins:$secs）",
                        "확인 대기 중 ($mins:$secs 남음)",
                        "等待確認，剩餘 $mins:$secs",
                    ),
                    style = MaterialTheme.typography.labelMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(14.dp))
            QrLoginBlankButtonHint()

            if (errorMessage != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onOpenBrowser,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ButtonDefaults.MediumContainerHeight),
                contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (waiting.browserOpened) {
                        tr("重新打开浏览器", "Open browser again", "ブラウザをもう一度開く", "브라우저 다시 열기", "重新開啟瀏覽器")
                    } else {
                        tr("打开浏览器登录", "Open browser to sign in", "ブラウザでログインを開く", "브라우저에서 로그인 열기", "開啟瀏覽器登入")
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    onCopyLink()
                    linkCopied = true
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ButtonDefaults.MediumContainerHeight),
                contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(
                    imageVector = if (linkCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (linkCopied) {
                        tr("已复制登录链接", "Sign-in link copied", "リンクをコピーしました", "로그인 링크 복사됨", "已複製登入連結")
                    } else {
                        tr("复制登录链接", "Copy sign-in link", "ログインリンクをコピー", "로그인 링크 복사", "複製登入連結")
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) {
                Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QrLoginInlinePanel(
    browserAuth: BrowserAuthState,
    errorMessage: String?,
    onRefresh: () -> Unit,
    onCopyLink: (String) -> Unit,
) {
    val waiting = (browserAuth as? BrowserAuthState.AwaitingConfirmation)
        ?.takeIf { it.mode == DeviceAuthMode.QR_CODE }
    val isStarting = (browserAuth as? BrowserAuthState.Starting)?.mode == DeviceAuthMode.QR_CODE

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (waiting == null) {
                if (isStarting) {
                    Spacer(Modifier.height(24.dp))
                    CompactProgressIndicator(size = 28.dp)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = tr(
                            "正在生成二维码…",
                            "Generating QR code…",
                            "QR コードを作成中…",
                            "QR 코드 생성 중…",
                            "正在產生二維碼…",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(24.dp))
                } else {
                    Spacer(Modifier.height(12.dp))
                    if (errorMessage != null) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    FilledTonalButton(
                        onClick = onRefresh,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr("重新生成二维码", "Regenerate QR code", "QR コードを再作成", "QR 코드 다시 생성", "重新產生二維碼"))
                    }
                    Spacer(Modifier.height(12.dp))
                }
            } else {
                var remainingSeconds by remember(waiting.txId) {
                    mutableLongStateOf((waiting.expiresAtEpochSec - Clock.System.now().epochSeconds).coerceAtLeast(0L))
                }
                var linkCopied by remember(waiting.txId) { mutableStateOf(false) }
                LaunchedEffect(waiting.txId) {
                    while (true) {
                        val left = (waiting.expiresAtEpochSec - Clock.System.now().epochSeconds).coerceAtLeast(0L)
                        remainingSeconds = left
                        if (left <= 0L) break
                        delay(1_000L)
                    }
                }
                LaunchedEffect(linkCopied) {
                    if (linkCopied) {
                        delay(2_000L)
                        linkCopied = false
                    }
                }

                val expired = remainingSeconds <= 0L
                val mins = (remainingSeconds / 60L).toString().padStart(2, '0')
                val secs = (remainingSeconds % 60L).toString().padStart(2, '0')
                val qrMatrix = remember(waiting.qrLoginUrl) {
                    runCatching { QrCodeMatrix.encode(waiting.qrLoginUrl) }.getOrNull()
                }

                Text(
                    text = tr(
                        "使用 PikPak 客户端或手机浏览器扫码，并在页面中确认授权。",
                        "Scan with the PikPak app or your phone browser, then confirm on the page.",
                        "PikPak アプリまたはスマートフォンのブラウザで読み取り、画面で承認してください。",
                        "PikPak 앱이나 휴대폰 브라우저로 스캔한 뒤 페이지에서 승인해 주세요.",
                        "使用 PikPak 用戶端或手機瀏覽器掃碼，並在頁面中確認授權。",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                if (qrMatrix != null) {
                    Spacer(Modifier.height(14.dp))
                    Box(contentAlignment = Alignment.Center) {
                        // Always keep a crisp white quiet zone so scanners read reliably in dark theme too.
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color.White,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                        ) {
                            QrCodeCanvas(
                                matrix = qrMatrix,
                                modifier = Modifier
                                    .padding(14.dp)
                                    .size(168.dp),
                            )
                        }
                        if (expired) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                FilledTonalButton(
                                    onClick = onRefresh,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(tr("刷新二维码", "Refresh QR code", "QR コードを更新", "QR 코드 새로고침", "重新整理二維碼"))
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!expired) {
                        CompactProgressIndicator(size = 18.dp)
                    }
                    Text(
                        text = if (expired) {
                            tr("二维码已过期", "QR code expired", "QR コードの有効期限が切れました", "QR 코드가 만료되었습니다", "二維碼已過期")
                        } else {
                            tr(
                                "等待确认，剩余 $mins:$secs",
                                "Waiting for confirmation ($mins:$secs left)",
                                "確認待機中（残り $mins:$secs）",
                                "확인 대기 중 ($mins:$secs 남음)",
                                "等待確認，剩餘 $mins:$secs",
                            )
                        },
                        style = MaterialTheme.typography.labelMedium.tabular,
                        color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(Modifier.height(14.dp))
                QrLoginBlankButtonHint()

                if (errorMessage != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(Modifier.height(10.dp))
                TextButton(
                    onClick = {
                        onCopyLink(waiting.qrLoginUrl)
                        linkCopied = true
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(
                        imageVector = if (linkCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (linkCopied) {
                            tr("已复制登录链接", "Sign-in link copied", "リンクをコピーしました", "로그인 링크 복사됨", "已複製登入連結")
                        } else {
                            tr("复制登录链接", "Copy sign-in link", "ログインリンクをコピー", "로그인 링크 복사", "複製登入連結")
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun QrCodeCanvas(
    matrix: QrCodeMatrix,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.clearAndSetSemantics {}) {
        val n = matrix.size
        val cell = minOf(size.width, size.height) / n
        val offsetX = (size.width - cell * n) / 2f
        val offsetY = (size.height - cell * n) / 2f
        val moduleColor = Color(0xFF111318)
        // Slight overlap (+0.5px) prevents hairline antialiasing seams between adjacent dark modules.
        val drawCell = cell + 0.5f
        for (y in 0 until n) {
            for (x in 0 until n) {
                if (matrix[x, y]) {
                    drawRect(
                        color = moduleColor,
                        topLeft = Offset(offsetX + x * cell, offsetY + y * cell),
                        size = Size(drawCell, drawCell),
                    )
                }
            }
        }
    }
}

/**
 * PikPak `/drive/qr-login` 按钮样式引用未定义的 `--primary-color` 导致白底白字隐身时的操作示意。
 */
@Composable
private fun QrLoginBlankButtonHint(
    modifier: Modifier = Modifier,
) {
    val switchAccountLabel = tr(
        "切换账号",
        "Switch account",
        "アカウント切替",
        "계정 전환",
        "切換帳號",
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QrLoginBlankButtonSchematic(
                switchAccountLabel = switchAccountLabel,
                modifier = Modifier.size(width = 104.dp, height = 120.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = tr(
                        "看不到确认按钮？",
                        "Can’t see the confirm button?",
                        "確認ボタンが見えない場合",
                        "확인 버튼이 보이지 않나요?",
                        "看不到確認按鈕？",
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr(
                        "PikPak 网页目前存在显示问题，确认按钮可能不可见。点击「切换账号」上方的空白处即可确认登录。",
                        "PikPak’s web page currently has a display issue that hides the confirm button. Tap the blank area above “Switch account” to confirm.",
                        "現在 PikPak のウェブページに表示不具合があり、確認ボタンが見えないことがあります。「アカウント切替」の上の空白部分をタップして確認してください。",
                        "현재 PikPak 웹페이지의 표시 오류로 확인 버튼이 보이지 않을 수 있습니다. ‘계정 전환’ 위쪽의 빈 영역을 눌러 로그인을 확인하세요.",
                        "PikPak 網頁目前存在顯示問題，確認按鈕可能不可見。點選「切換帳號」上方的空白處即可確認登入。",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun QrLoginBlankButtonSchematic(
    switchAccountLabel: String,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val reducedMotion = LocalPikoMotion.current.reduced
    val textMeasurer = rememberTextMeasurer()

    val cycle = if (reducedMotion) {
        0.42f
    } else {
        val transition = rememberInfiniteTransition(label = "qrBlankHintClick")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2_400, easing = androidx.compose.animation.core.LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "qrBlankHintPhase",
        ).value
    }

    val pageFill = colorScheme.surface
    val pageBorder = colorScheme.outlineVariant
    val iconStroke = colorScheme.outline
    val titleBar = colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
    val subtitleBar = colorScheme.onSurfaceVariant.copy(alpha = 0.24f)
    val primary = colorScheme.primary
    val targetFill = colorScheme.primaryContainer
    val switchLabelColor = colorScheme.onSurfaceVariant
    val switchLabelStyle = MaterialTheme.typography.labelSmall.copy(
        color = switchLabelColor,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Normal,
    )
    val cursorFill = colorScheme.onSurface
    val cursorOutline = colorScheme.surface

    Canvas(
        modifier = modifier.clearAndSetSemantics {},
    ) {
        val w = size.width
        val h = size.height
        val pageRadius = 10.dp.toPx()

        // Mini browser page card
        drawRoundRect(
            color = pageFill,
            size = size,
            cornerRadius = CornerRadius(pageRadius, pageRadius),
        )
        drawRoundRect(
            color = pageBorder,
            size = size,
            cornerRadius = CornerRadius(pageRadius, pageRadius),
            style = Stroke(width = 1.dp.toPx()),
        )

        // Subtle browser address bar line
        val headerY = h * 0.125f
        drawLine(
            color = pageBorder.copy(alpha = 0.7f),
            start = Offset(0f, headerY),
            end = Offset(w, headerY),
            strokeWidth = 0.75.dp.toPx(),
        )
        val urlPillW = w * 0.48f
        val urlPillH = 3.dp.toPx()
        drawRoundRect(
            color = pageBorder.copy(alpha = 0.7f),
            topLeft = Offset((w - urlPillW) / 2f, (headerY - urlPillH) / 2f),
            size = Size(urlPillW, urlPillH),
            cornerRadius = CornerRadius(urlPillH / 2f, urlPillH / 2f),
        )

        // Mini monitor + play triangle icon matching PikPak's qr-login page
        val monitorW = w * 0.30f
        val monitorH = monitorW * 0.66f
        val monitorX = (w - monitorW) / 2f
        val monitorY = h * 0.19f
        val monitorStrokePx = 1.2.dp.toPx()
        drawRoundRect(
            color = iconStroke,
            topLeft = Offset(monitorX, monitorY),
            size = Size(monitorW, monitorH),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = Stroke(width = monitorStrokePx),
        )
        val standW = monitorW * 0.44f
        val standY = monitorY + monitorH + 2.5.dp.toPx()
        drawLine(
            color = iconStroke,
            start = Offset((w - standW) / 2f, standY),
            end = Offset((w + standW) / 2f, standY),
            strokeWidth = monitorStrokePx,
            cap = StrokeCap.Round,
        )
        val playCx = w / 2f + 0.5.dp.toPx()
        val playCy = monitorY + monitorH / 2f
        val playR = monitorH * 0.24f
        val playPath = Path().apply {
            moveTo(playCx - playR * 0.75f, playCy - playR)
            lineTo(playCx + playR, playCy)
            lineTo(playCx - playR * 0.75f, playCy + playR)
            close()
        }
        drawPath(path = playPath, color = iconStroke.copy(alpha = 0.7f))

        // Skeleton lines for account request title & subtitle
        val line1W = w * 0.62f
        val line1H = 3.dp.toPx()
        val line1Y = standY + 6.dp.toPx()
        drawRoundRect(
            color = titleBar,
            topLeft = Offset((w - line1W) / 2f, line1Y),
            size = Size(line1W, line1H),
            cornerRadius = CornerRadius(line1H / 2f, line1H / 2f),
        )
        val line2W = w * 0.40f
        val line2H = 2.5.dp.toPx()
        val line2Y = line1Y + line1H + 4.dp.toPx()
        drawRoundRect(
            color = subtitleBar,
            topLeft = Offset((w - line2W) / 2f, line2Y),
            size = Size(line2W, line2H),
            cornerRadius = CornerRadius(line2H / 2f, line2H / 2f),
        )

        // Click timeline:
        // 0.00..0.10 fade in at start, 0.06..0.34 move in, 0.34..0.52 press + release,
        // 0.40..0.76 ripple, 0.76..0.88 fade out in place, 0.88..1.00 pause before teleport reset
        fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        val approach = if (reducedMotion) 1f else smoothStep(0.06f, 0.34f, cycle)
        val cursorAlpha = if (reducedMotion) {
            1f
        } else {
            smoothStep(0.00f, 0.10f, cycle) * (1f - smoothStep(0.76f, 0.88f, cycle))
        }
        val pressDown = if (reducedMotion) {
            0f
        } else {
            smoothStep(0.34f, 0.41f, cycle) * (1f - smoothStep(0.45f, 0.54f, cycle))
        }
        val rippleProgress = if (reducedMotion) 0.45f else ((cycle - 0.40f) / 0.36f).coerceIn(0f, 1f)
        val showRipple = reducedMotion || cycle in 0.40f..0.76f

        // Dashed highlight where the invisible Confirm button sits
        val btnW = w * 0.76f
        val btnH = 18.dp.toPx()
        val btnX = (w - btnW) / 2f
        val btnY = h * 0.59f
        val btnRadius = 5.dp.toPx()
        val fillAlpha = 0.42f + pressDown * 0.45f
        drawRoundRect(
            color = targetFill.copy(alpha = fillAlpha),
            topLeft = Offset(btnX, btnY),
            size = Size(btnW, btnH),
            cornerRadius = CornerRadius(btnRadius, btnRadius),
        )
        drawRoundRect(
            color = primary,
            topLeft = Offset(btnX, btnY),
            size = Size(btnW, btnH),
            cornerRadius = CornerRadius(btnRadius, btnRadius),
            style = Stroke(
                width = 1.25.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(
                    intervals = floatArrayOf(4.dp.toPx(), 3.dp.toPx()),
                    phase = 0f,
                ),
            ),
        )

        // "Switch account" anchor label below the blank button (drawn before pointer so pointer sits on top)
        val maxLabelWidth = (w - 10.dp.toPx()).toInt().coerceAtLeast(1)
        val measured = textMeasurer.measure(
            text = switchAccountLabel,
            style = switchLabelStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = maxLabelWidth),
        )
        val labelX = kotlin.math.round((w - measured.size.width) / 2f)
        val labelY = kotlin.math.round(btnY + btnH + 7.dp.toPx())
        drawText(
            textLayoutResult = measured,
            topLeft = Offset(labelX, labelY),
        )

        // Click ripple expanding from the pointer tip inside the blank button area
        val targetTip = Offset(w * 0.54f, btnY + btnH * 0.54f)
        if (showRipple) {
            val rippleRadius = 2.dp.toPx() + rippleProgress * 9.dp.toPx()
            val rippleAlpha = if (reducedMotion) 0.35f else (1f - rippleProgress) * 0.65f
            drawCircle(
                color = primary.copy(alpha = rippleAlpha),
                radius = rippleRadius,
                center = targetTip,
                style = Stroke(width = 1.3.dp.toPx()),
            )
        }

        // Pointer arrow performing the click gesture
        val restTip = Offset(w * 0.76f, btnY + btnH + 11.dp.toPx())
        val tipX = restTip.x + (targetTip.x - restTip.x) * approach
        val tipY = restTip.y + (targetTip.y - restTip.y) * approach
        val scale = (1f - pressDown * 0.14f) * 1.dp.toPx()
        val pointerPath = Path().apply {
            moveTo(tipX, tipY)
            lineTo(tipX, tipY + 13.5f * scale)
            lineTo(tipX + 3.4f * scale, tipY + 10.4f * scale)
            lineTo(tipX + 6.0f * scale, tipY + 15.2f * scale)
            lineTo(tipX + 8.0f * scale, tipY + 14.1f * scale)
            lineTo(tipX + 5.5f * scale, tipY + 9.4f * scale)
            lineTo(tipX + 9.8f * scale, tipY + 9.4f * scale)
            close()
        }
        if (cursorAlpha > 0.01f) {
            drawPath(
                path = pointerPath,
                color = cursorOutline.copy(alpha = cursorAlpha),
                style = Stroke(
                    width = 2.2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = androidx.compose.ui.graphics.StrokeJoin.Round,
                ),
            )
            drawPath(
                path = pointerPath,
                color = cursorFill.copy(alpha = cursorAlpha),
            )
        }
    }
}

private val FormMaxWidth = 400.dp
