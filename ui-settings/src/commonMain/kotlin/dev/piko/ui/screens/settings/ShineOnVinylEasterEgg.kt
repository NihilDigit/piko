package dev.piko.ui.screens.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import dev.piko.shared.i18n.tr
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.resources.Res
import dev.piko.ui.resources.wywh_emblem
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.LocalWindowVisible
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

/**
 * Syd's Theme（Shine On You Crazy Diamond 04:08 处）四个标志性音符与原版四元素象限一一对应：
 * - B♭3 (D弦8品)  -> 左上（火 / 热浪日出）
 * - F4  (B弦6品)  -> 右上（风 / 晴空）
 * - G3  (G弦空弦) -> 右下（水 / 碧海浪花）
 * - E4  (E弦空弦) -> 左下（土 / 金黄沙漠）
 *
 * [staffSlot] 表示音符在五线谱上的相对垂直槽位（0f 为最顶线，4f 为最底线），直观呈现“低-高-更低-高”轮廓。
 */
private data class ShineOnNote(
    val id: Int,
    val label: String,
    val hasFlat: Boolean,
    val frequencyHz: Float,
    val tint: Color,
    val startAngleDeg: Float,
    val staffSlot: Float,
    val lyricLine: String,
)

private val SYDS_THEME_NOTES = listOf(
    ShineOnNote(
        id = 0,
        label = "B♭",
        hasFlat = true,
        frequencyHz = 233.08f,
        tint = Color(0xFFE86F82),
        startAngleDeg = -180f,
        staffSlot = 3.0f,
        lyricLine = "Remember when you were young,",
    ),
    ShineOnNote(
        id = 1,
        label = "F",
        hasFlat = false,
        frequencyHz = 349.23f,
        tint = Color(0xFF70ACE0),
        startAngleDeg = -90f,
        staffSlot = 0.7f,
        lyricLine = "You shone like the sun.",
    ),
    ShineOnNote(
        id = 2,
        label = "G",
        hasFlat = false,
        frequencyHz = 196.00f,
        tint = Color(0xFF3CA688),
        startAngleDeg = 0f,
        staffSlot = 3.85f,
        lyricLine = "Shine on,",
    ),
    ShineOnNote(
        id = 3,
        label = "E",
        hasFlat = false,
        frequencyHz = 329.63f,
        tint = Color(0xFFF0B436),
        startAngleDeg = 90f,
        staffSlot = 1.25f,
        lyricLine = "You crazy diamond.",
    ),
)

private data class SoundRipple(
    val id: Long,
    val color: Color,
    val createdAtSec: Float,
    val boost: Boolean = false,
)

/**
 * Pink Floyd《Wish You Were Here》(1975) 全屏彩蛋。
 *
 * 顶部仅留一个关闭键；中央呈现原版 1975 黑色封套上的 George Hardie 四元素机械握手圆标，
 * 下方为五线谱高低错落的四个音符（B♭3 - F4 - G3 - E4）。
 * 未按顺序弹完四个音符前不剧透歌名与歌词；依次触发四音符后，四句致敬歌词快速浮现。
 */
@Composable
internal fun ShineOnVinylEasterEgg(onDismiss: () -> Unit) {
    val platform = LocalPikoPlatform.current
    val reducedMotion = LocalPikoMotion.current.reduced
    val windowVisible = LocalWindowVisible.current
    val scope = rememberCoroutineScope()

    platform.FullscreenDialog(
        onDismiss = onDismiss,
        immersive = true,
        systemBarsVisible = false,
    ) {
        val focusRequester = remember { FocusRequester() }

        var elapsedSec by remember { mutableFloatStateOf(0f) }
        var sequenceProgress by remember { mutableIntStateOf(0) }
        var resonated by remember { mutableStateOf(false) }
        var revealedLines by remember { mutableIntStateOf(0) }
        var activeNoteId by remember { mutableIntStateOf(-1) }
        var activeTint by remember { mutableStateOf(SYDS_THEME_NOTES[0].tint) }

        val pulseEnergy = remember { Animatable(0f) }
        val resonanceEnergy = remember { Animatable(0f) }
        val ripples = remember { mutableStateListOf<SoundRipple>() }
        var nextRippleId by remember { mutableLongStateOf(1L) }

        fun playNote(note: ShineOnNote) {
            activeNoteId = note.id
            activeTint = note.tint
            val toneDuration = when (note.id) {
                0 -> 3600
                1 -> 3000
                2 -> 2600
                else -> 3800
            }
            platform.playSynthTone(note.frequencyHz, durationMs = toneDuration)

            if (!reducedMotion) {
                ripples.add(SoundRipple(nextRippleId++, note.tint, elapsedSec))
                if (ripples.size > 10) ripples.removeAt(0)
            }

            scope.launch {
                pulseEnergy.snapTo(1f)
                pulseEnergy.animateTo(0f, tween(if (reducedMotion) 0 else 900, easing = FastOutSlowInEasing))
            }

            val nextProgress = when {
                note.id == sequenceProgress -> sequenceProgress + 1
                note.id == 0 -> 1
                else -> 0
            }
            sequenceProgress = nextProgress
            if (nextProgress == SYDS_THEME_NOTES.size) {
                val firstTime = !resonated
                resonated = true
                sequenceProgress = 0
                if (!reducedMotion) {
                    ripples.add(SoundRipple(nextRippleId++, Color(0xFFF5D88E), elapsedSec, boost = true))
                }
                scope.launch {
                    resonanceEnergy.snapTo(1f)
                    resonanceEnergy.animateTo(0.42f, tween(if (reducedMotion) 0 else 1800, easing = FastOutSlowInEasing))
                }
                if (firstTime) {
                    scope.launch {
                        if (reducedMotion) {
                            revealedLines = SYDS_THEME_NOTES.size
                        } else {
                            // 贴合原曲 Part IV（08:44）真实呼吸节奏：
                            // Remember when you were young, -> (+2.2s) You shone like the sun. -> (+3.8s 器乐留白) Shine on, -> (+1.25s) You crazy diamond.
                            val lineDelaysMs = longArrayOf(2200L, 3800L, 1250L, 0L)
                            for (line in 1..SYDS_THEME_NOTES.size) {
                                revealedLines = line
                                val waitMs = lineDelaysMs[line - 1]
                                if (waitMs > 0L) delay(waitMs)
                            }
                        }
                    }
                }
            }
        }

        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
        }

        LaunchedEffect(reducedMotion, windowVisible) {
            if (reducedMotion || !windowVisible) {
                if (reducedMotion && ripples.isNotEmpty()) ripples.clear()
                return@LaunchedEffect
            }
            while (true) {
                if (ripples.isEmpty()) {
                    snapshotFlow { ripples.isNotEmpty() }.first { it }
                }
                var lastNanos = 0L
                while (ripples.isNotEmpty()) {
                    withFrameNanos { frameNanos ->
                        if (lastNanos != 0L) {
                            val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                            elapsedSec += dt
                            ripples.removeAll { elapsedSec - it.createdAtSec > 2.2f }
                        }
                        lastNanos = frameNanos
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF060709))
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Escape -> {
                            onDismiss()
                            true
                        }
                        Key.One, Key.A -> {
                            playNote(SYDS_THEME_NOTES[0])
                            true
                        }
                        Key.Two, Key.S -> {
                            playNote(SYDS_THEME_NOTES[1])
                            true
                        }
                        Key.Three, Key.D -> {
                            playNote(SYDS_THEME_NOTES[2])
                            true
                        }
                        Key.Four, Key.F -> {
                            playNote(SYDS_THEME_NOTES[3])
                            true
                        }
                        else -> false
                    }
                },
        ) {
            // 主舞台：中央原版四元素机械握手圆标 + 触发后快速浮现的四句歌词 + 底部五线谱四音符
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(top = 52.dp, bottom = 26.dp, start = 24.dp, end = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // 上半部：原版四元素机械握手圆标 + 动态声波光环与四象限脉冲
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    val emblemDp = min(maxWidth, maxHeight).coerceAtMost(380.dp) * 0.90f
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        // 底层环境光晕与扩散声波涟漪
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val center = Offset(size.width * 0.5f, size.height * 0.5f)
                            val r = (emblemDp.toPx() * 0.42f)

                            val ambientAlpha = 0.14f + pulseEnergy.value * 0.18f + resonanceEnergy.value * 0.15f
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(activeTint.copy(alpha = ambientAlpha), Color.Transparent),
                                    center = center,
                                    radius = r * 2.0f,
                                ),
                                radius = r * 2.0f,
                                center = center,
                            )

                            for (wave in ripples) {
                                val age = ((elapsedSec - wave.createdAtSec) / if (wave.boost) 2.0f else 1.45f).coerceIn(0f, 1f)
                                val eased = 1f - (1f - age) * (1f - age)
                                val waveR = r * 1.02f + eased * r * (if (wave.boost) 1.08f else 0.74f)
                                val alpha = (1f - age) * (if (wave.boost) 0.70f else 0.46f)
                                drawCircle(
                                    color = wave.color.copy(alpha = alpha),
                                    radius = waveR,
                                    center = center,
                                    style = Stroke(width = if (wave.boost) 2.4f else 1.5f),
                                )
                            }
                        }

                        // 原版高清四元素机械握手圆标（已去除左上剧透文字，边缘羽化无缝融入深黑底）
                        Image(
                            painter = painterResource(Res.drawable.wywh_emblem),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .size(emblemDp)
                                .pointerInput(Unit) {
                                    detectTapGestures { tap ->
                                        val cx = size.width * 0.5f
                                        val cy = size.height * 0.5f
                                        val r = size.width * 0.46f
                                        val dx = tap.x - cx
                                        val dy = tap.y - cy
                                        if (hypot(dx, dy) <= r) {
                                            val deg = atan2(dy, dx) * (180f / PI.toFloat())
                                            val noteIdx = when {
                                                deg >= -180f && deg < -90f -> 0
                                                deg >= -90f && deg < 0f -> 1
                                                deg >= 0f && deg < 90f -> 2
                                                else -> 3
                                            }
                                            playNote(SYDS_THEME_NOTES[noteIdx])
                                        }
                                    }
                                },
                        )

                        // 叠加在原图上的柔和象限高光脉冲与共鸣金环
                        Canvas(modifier = Modifier.size(emblemDp)) {
                            val c = Offset(size.width * 0.5f, size.height * 0.5f)
                            val innerR = size.width * (226f / 560f)
                            if (activeNoteId in SYDS_THEME_NOTES.indices && pulseEnergy.value > 0.02f) {
                                val arcRect = Rect(c.x - innerR, c.y - innerR, c.x + innerR, c.y + innerR)
                                drawArc(
                                    color = Color.White.copy(alpha = pulseEnergy.value * 0.20f),
                                    startAngle = SYDS_THEME_NOTES[activeNoteId].startAngleDeg,
                                    sweepAngle = 90f,
                                    useCenter = true,
                                    topLeft = arcRect.topLeft,
                                    size = Size(innerR * 2f, innerR * 2f),
                                )
                            }
                            if (resonated) {
                                drawCircle(
                                    color = Color(0xFFF5D88E).copy(alpha = 0.28f + resonanceEnergy.value * 0.35f),
                                    radius = size.width * (252f / 560f),
                                    center = c,
                                    style = Stroke(width = 1.6f),
                                )
                            }
                        }
                    }
                }

                // 中部：四句致敬歌词（仅在按顺序弹完四个音符后快速依次浮现，事前不剧透）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SYDS_THEME_NOTES.forEachIndexed { idx, note ->
                        val visible = resonated && idx < revealedLines
                        val isFinalPair = idx >= 2
                        Box(
                            modifier = Modifier.height(if (isFinalPair) 24.dp else 21.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = visible,
                                enter = fadeIn(tween(if (reducedMotion) 0 else 900, easing = FastOutSlowInEasing)) +
                                    slideInVertically(tween(if (reducedMotion) 0 else 850, easing = FastOutSlowInEasing)) { it / 3 },
                            ) {
                                Text(
                                    text = note.lyricLine,
                                    color = if (isFinalPair) Color(0xFFF6E4BE) else Color.White.copy(alpha = 0.78f),
                                    fontSize = if (isFinalPair) 17.sp else 15.sp,
                                    fontFamily = FontFamily.Serif,
                                    fontStyle = FontStyle.Italic,
                                    fontWeight = if (isFinalPair) FontWeight.Medium else FontWeight.Normal,
                                    letterSpacing = 0.4.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Box(modifier = Modifier.height(16.dp), contentAlignment = Alignment.Center) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = resonated && revealedLines >= SYDS_THEME_NOTES.size,
                            enter = fadeIn(tween(if (reducedMotion) 0 else 1200, delayMillis = 1600, easing = FastOutSlowInEasing)),
                        ) {
                            Text(
                                text = "Shine On You Crazy Diamond (Pts. 1-9) — Pink Floyd",
                                color = Color.White.copy(alpha = 0.46f),
                                fontSize = 11.sp,
                                letterSpacing = 0.6.sp,
                                fontFamily = FontFamily.Serif,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                // 底部：五线谱高低错落的四个真实音符（B♭3 - F4 - G3 - E4）
                MusicalStaffNotesBar(
                    activeNoteId = activeNoteId,
                    pulse = pulseEnergy.value,
                    sequenceProgress = sequenceProgress,
                    resonated = resonated,
                    onPlayNote = ::playNote,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 360.dp)
                        .height(92.dp),
                )
            }

            // 顶部整行仅保留右上角一个关闭键
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .safeDrawingPadding()
                    .padding(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = tr("关闭", "Close", "閉じる", "닫기", "關閉"),
                    tint = Color.White.copy(alpha = 0.78f),
                )
            }
        }
    }
}

/**
 * 极简五线谱四音符交互条：
 * 五条纤细银线承托四个按真实音高高低错落排布的倾斜椭圆符头与符干（B♭3、F4、G3、E4）。
 */
@Composable
private fun MusicalStaffNotesBar(
    activeNoteId: Int,
    pulse: Float,
    sequenceProgress: Int,
    resonated: Boolean,
    onPlayNote: (ShineOnNote) -> Unit,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier.pointerInput(Unit) {
            detectTapGestures { tap ->
                if (size.width <= 0) return@detectTapGestures
                val colWidth = size.width / 4f
                val idx = (tap.x / colWidth).toInt().coerceIn(0, SYDS_THEME_NOTES.lastIndex)
                onPlayNote(SYDS_THEME_NOTES[idx])
            }
        },
    ) {
        val w = size.width
        val h = size.height
        val staffTop = h * 0.24f
        val staffBottom = h * 0.76f
        val lineGap = (staffBottom - staffTop) / 4f

        val staffBrush = Brush.horizontalGradient(
            colors = listOf(
                Color.Transparent,
                Color.White.copy(alpha = 0.18f),
                Color.White.copy(alpha = 0.22f),
                Color.White.copy(alpha = 0.18f),
                Color.Transparent,
            ),
        )
        for (i in 0..4) {
            val y = staffTop + i * lineGap
            drawLine(
                brush = staffBrush,
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1.1f,
            )
        }

        val colWidth = w / 4f
        val headRx = (lineGap * 0.66f).coerceIn(7f, 12f)
        val headRy = headRx * 0.72f
        val stemHeight = lineGap * 2.55f

        SYDS_THEME_NOTES.forEachIndexed { idx, note ->
            val cx = colWidth * (idx + 0.5f)
            val cy = staffTop + note.staffSlot * lineGap
            val isActive = activeNoteId == note.id && pulse > 0.05f
            val isLit = resonated || idx < sequenceProgress
            val isNextHint = !resonated && sequenceProgress == idx

            val noteColor = when {
                isActive -> note.tint
                isLit -> note.tint.copy(alpha = 0.92f)
                isNextHint -> Color.White.copy(alpha = 0.92f)
                else -> Color.White.copy(alpha = 0.50f)
            }

            if (isActive || isNextHint) {
                val glowAlpha = if (isActive) 0.42f * pulse else 0.16f
                val glowR = headRx * (if (isActive) 3.4f + pulse * 1.4f else 2.5f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(note.tint.copy(alpha = glowAlpha), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = glowR,
                    ),
                    radius = glowR,
                    center = Offset(cx, cy),
                )
            }

            if (note.hasFlat) {
                val fx = cx - headRx * 1.95f
                val flatTop = cy - headRy * 2.2f
                val flatBot = cy + headRy * 0.75f
                drawLine(
                    color = noteColor,
                    start = Offset(fx, flatTop),
                    end = Offset(fx, flatBot),
                    strokeWidth = 1.8f,
                    cap = StrokeCap.Round,
                )
                val belly = Path().apply {
                    moveTo(fx, cy - headRy * 0.15f)
                    cubicTo(
                        fx + headRx * 0.95f,
                        cy - headRy * 0.65f,
                        fx + headRx * 0.90f,
                        cy + headRy * 0.45f,
                        fx,
                        flatBot,
                    )
                }
                drawPath(belly, color = noteColor, style = Stroke(width = 1.7f, cap = StrokeCap.Round))
            }

            val stemUp = note.staffSlot >= 2.0f
            val stemX = if (stemUp) cx + headRx * 0.86f else cx - headRx * 0.86f
            val stemEndY = if (stemUp) cy - stemHeight else cy + stemHeight
            drawLine(
                color = noteColor,
                start = Offset(stemX, cy),
                end = Offset(stemX, stemEndY),
                strokeWidth = 2.0f,
                cap = StrokeCap.Round,
            )

            rotate(degrees = -22f, pivot = Offset(cx, cy)) {
                drawOval(
                    color = noteColor,
                    topLeft = Offset(cx - headRx, cy - headRy),
                    size = Size(headRx * 2f, headRy * 2f),
                )
            }
        }
    }
}
