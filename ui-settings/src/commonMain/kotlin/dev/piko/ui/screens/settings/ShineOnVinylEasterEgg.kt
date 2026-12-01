package dev.piko.ui.screens.settings

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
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
import dev.piko.ui.audio.SynthScoreNote
import dev.piko.ui.audio.synthesizeShineOnScorePcm16
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.resources.Res
import dev.piko.ui.resources.wywh_emblem
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.LocalWindowVisible
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource

/**
 * Syd's Theme（Shine On You Crazy Diamond 04:08 处）四个标志性音符与原版四元素象限一一对应：
 * - B♭3 (D弦8品)  -> 左上（火 / 热浪日出）
 * - F4  (B弦6品)  -> 右上（风 / 晴空）
 * - G3  (G弦空弦) -> 右下（水 / 碧海浪花）
 * - E4  (E弦空弦) -> 左下（土 / 金黄沙漠）
 *
 * [staffSlot] 表示音符在解谜五线谱上的相对垂直槽位（0f 为最顶线，4f 为最底线），直观呈现“低-高-更低-高”轮廓。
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

private val COLOR_FIRE = Color(0xFFE86F82)
private val COLOR_WIND = Color(0xFF70ACE0)
private val COLOR_WATER = Color(0xFF3CA688)
private val COLOR_EARTH = Color(0xFFF0B436)
private val COLOR_GOLD = Color(0xFFF5D88E)

private val SYDS_THEME_NOTES = listOf(
    ShineOnNote(
        id = 0,
        label = "B♭",
        hasFlat = true,
        frequencyHz = 233.08f,
        tint = COLOR_FIRE,
        startAngleDeg = -180f,
        staffSlot = 3.0f,
        lyricLine = "Remember when you were young,",
    ),
    ShineOnNote(
        id = 1,
        label = "F",
        hasFlat = false,
        frequencyHz = 349.23f,
        tint = COLOR_WIND,
        startAngleDeg = -90f,
        staffSlot = 0.7f,
        lyricLine = "You shone like the sun.",
    ),
    ShineOnNote(
        id = 2,
        label = "G",
        hasFlat = false,
        frequencyHz = 196.00f,
        tint = COLOR_WATER,
        startAngleDeg = 0f,
        staffSlot = 3.85f,
        lyricLine = "Shine on,",
    ),
    ShineOnNote(
        id = 3,
        label = "E",
        hasFlat = false,
        frequencyHz = 329.63f,
        tint = COLOR_EARTH,
        startAngleDeg = 90f,
        staffSlot = 1.25f,
        lyricLine = "You crazy diamond.",
    ),
)

/**
 * 动态演奏谱面中的一个音符（采用高音八度记谱法，与吉他/男高音谱表一致：发声在原曲演唱八度 G3–G4，
 * 谱面落在高音谱表五线内 G4–G5）。
 * [staffStep] 为高音谱号下的自然音级步数（-1f = G5 上加间，0f = F5 最顶线，1f = E5，2f = D5，
 * 3f = C5，4f = B4，5f = A4，6f = G4）。
 */
internal data class ShineOnScoreNote(
    val timeMs: Long,
    val durationMs: Int,
    val frequencyHz: Float,
    val staffStep: Float,
    val hasFlat: Boolean,
    val tint: Color,
    val lyricLineIndex: Int? = null,
)

/**
 * 《Shine On You Crazy Diamond (Part IV, 08:44)》原曲 12/8 拍 G 小调主歌真实演唱音高（G3–G4，高音八度记谱法）：
 * - Line 1 (0.00s): "Remember when you were young,"  — G3 - D4 - C4 - D4 - F4 - C4 - D4 (Gm)
 * - Line 2 (5.65s): "You shone like the sun."        — B♭3 - B♭3 - C4 - D♭4 - D4 (F# -> B♭)
 * - Line 3 (9.78s): "Shine on,"                      — G4 - G4 (E♭ -> E♭/D)
 * - Line 4 (11.96s): "You crazy diamond."            — F4 - E♭4 - D4 - F4 - E♭4 - D4 - C4 (Cm7 -> B♭ -> F)
 */
internal val SHINE_ON_SCORE: List<ShineOnScoreNote> = listOf(
    // Line 1: "Remember when you were young," (0.00s .. 3.21s)
    ShineOnScoreNote(timeMs = 0L, durationMs = 220, frequencyHz = 196.00f, staffStep = 6f, hasFlat = false, tint = COLOR_WATER, lyricLineIndex = 1),
    ShineOnScoreNote(timeMs = 217L, durationMs = 220, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),
    ShineOnScoreNote(timeMs = 435L, durationMs = 230, frequencyHz = 261.63f, staffStep = 3f, hasFlat = false, tint = COLOR_WIND),
    ShineOnScoreNote(timeMs = 652L, durationMs = 830, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),
    ShineOnScoreNote(timeMs = 1522L, durationMs = 230, frequencyHz = 349.23f, staffStep = 0f, hasFlat = false, tint = COLOR_WIND),
    ShineOnScoreNote(timeMs = 1739L, durationMs = 200, frequencyHz = 261.63f, staffStep = 3f, hasFlat = false, tint = COLOR_WIND),
    ShineOnScoreNote(timeMs = 1957L, durationMs = 1250, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),

    // Line 2: "You shone like the sun." (5.65s .. 8.36s)
    ShineOnScoreNote(timeMs = 5652L, durationMs = 220, frequencyHz = 233.08f, staffStep = 4f, hasFlat = true, tint = COLOR_FIRE, lyricLineIndex = 2),
    ShineOnScoreNote(timeMs = 5870L, durationMs = 435, frequencyHz = 233.08f, staffStep = 4f, hasFlat = true, tint = COLOR_FIRE),
    ShineOnScoreNote(timeMs = 6304L, durationMs = 420, frequencyHz = 261.63f, staffStep = 3f, hasFlat = false, tint = COLOR_WIND),
    ShineOnScoreNote(timeMs = 6739L, durationMs = 420, frequencyHz = 277.18f, staffStep = 2f, hasFlat = true, tint = COLOR_FIRE),
    ShineOnScoreNote(timeMs = 7174L, durationMs = 1250, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),

    // Line 3: "Shine on," (9.78s .. 11.88s)
    ShineOnScoreNote(timeMs = 9783L, durationMs = 1220, frequencyHz = 392.00f, staffStep = -1f, hasFlat = false, tint = COLOR_GOLD, lyricLineIndex = 3),
    ShineOnScoreNote(timeMs = 11087L, durationMs = 800, frequencyHz = 392.00f, staffStep = -1f, hasFlat = false, tint = COLOR_GOLD),

    // Line 4: "You crazy diamond." (11.96s .. 17.20s)
    ShineOnScoreNote(timeMs = 11957L, durationMs = 300, frequencyHz = 349.23f, staffStep = 0f, hasFlat = false, tint = COLOR_WIND, lyricLineIndex = 4),
    ShineOnScoreNote(timeMs = 12391L, durationMs = 2150, frequencyHz = 311.13f, staffStep = 1f, hasFlat = true, tint = COLOR_EARTH),
    ShineOnScoreNote(timeMs = 14565L, durationMs = 380, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),
    ShineOnScoreNote(timeMs = 15000L, durationMs = 435, frequencyHz = 349.23f, staffStep = 0f, hasFlat = false, tint = COLOR_WIND),
    ShineOnScoreNote(timeMs = 15435L, durationMs = 210, frequencyHz = 311.13f, staffStep = 1f, hasFlat = true, tint = COLOR_EARTH),
    ShineOnScoreNote(timeMs = 15652L, durationMs = 210, frequencyHz = 293.66f, staffStep = 2f, hasFlat = false, tint = COLOR_GOLD),
    ShineOnScoreNote(timeMs = 15870L, durationMs = 1550, frequencyHz = 261.63f, staffStep = 3f, hasFlat = false, tint = COLOR_GOLD),
)

private const val PERFORMANCE_TOTAL_MS = 17_800L

private data class AlbumPlatformLink(
    val label: () -> String,
    val url: String,
)

private val WYWH_ALBUM_LINKS: List<AlbumPlatformLink> = listOf(
    AlbumPlatformLink({ "Apple Music" }, "https://music.apple.com/album/wish-you-were-here/1065973975"),
    AlbumPlatformLink({ "Spotify" }, "https://open.spotify.com/album/0bCAjiUamIFqKJsekOYuRw"),
    AlbumPlatformLink({ "YouTube Music" }, "https://music.youtube.com/playlist?list=OLAK5uy_mzowhqljIOba8BVGEmVkeaWeL2S_bO4bw"),
    AlbumPlatformLink(
        { tr("网易云音乐", "NetEase Cloud", "網易雲音楽", "NetEase Cloud", "網易雲音樂") },
        "https://music.163.com/#/album?id=428486",
    ),
    AlbumPlatformLink(
        { tr("QQ 音乐", "QQ Music", "QQ Music", "QQ Music", "QQ 音樂") },
        "https://y.qq.com/n/ryqq/albumDetail/004Ic2OV3CHYwx",
    ),
)

/**
 * 原曲演唱八度（G3–G4）主旋律 + 极轻的柔和风琴衬底（仅作和声色彩，不抢主旋律）。
 */
private fun buildPerformanceSynthNotes(): List<SynthScoreNote> = buildList {
    for (note in SHINE_ON_SCORE) {
        add(
            SynthScoreNote(
                startMs = note.timeMs,
                durationMs = (note.durationMs + 160).coerceAtMost(2400),
                frequencyHz = note.frequencyHz,
                gain = 0.96f,
                isPad = false,
            ),
        )
    }
    fun addPadChord(startMs: Long, durMs: Int, vararg freqs: Float) {
        for (f in freqs) {
            add(SynthScoreNote(startMs = startMs, durationMs = durMs, frequencyHz = f, gain = 0.24f, isPad = true))
        }
    }
    addPadChord(0L, 4550, 98.00f, 146.83f) // Gm (G2, D3)
    addPadChord(4570L, 2600, 92.50f, 138.59f) // F# (F#2, C#3)
    addPadChord(7174L, 2600, 116.54f, 174.61f) // Bb (Bb2, F3)
    addPadChord(9783L, 1320, 155.56f, 233.08f) // Eb (Eb3, Bb3)
    addPadChord(11087L, 1320, 146.83f, 233.08f) // Eb/D (D3, Bb3)
    addPadChord(12391L, 1320, 130.81f, 196.00f) // Cm7 (C3, G3)
    addPadChord(13700L, 1320, 116.54f, 196.00f) // Eb/Bb (Bb2, G3)
    addPadChord(15000L, 2650, 174.61f, 220.00f) // F (F3, A3)
}

/** Syd's Theme 正确的四音符目标顺序始终为 B♭3 (0) -> F4 (1) -> G3 (2) -> E4 (3)。 */
internal val SYDS_THEME_TARGET_ORDER: List<Int> = listOf(0, 1, 2, 3)

/** 生成底部五线谱的随机打乱排布，保证不会恰好与 0, 1, 2, 3 相同。 */
internal fun shuffledPuzzleDisplayOrder(random: kotlin.random.Random = kotlin.random.Random): List<Int> {
    val indices = SYDS_THEME_TARGET_ORDER.toMutableList()
    do {
        indices.shuffle(random)
    } while (indices == SYDS_THEME_TARGET_ORDER)
    return indices
}

internal data class PuzzleStepOutcome(
    val nextProgress: Int,
    val matched: Boolean,
    val solved: Boolean,
)

/**
 * 推进 Syd's Theme 四音符解谜进度（目标顺序固定为 B♭ -> F -> G -> E）：
 * - 命中当前期望音符时进度 +1；
 * - 按错时若恰好命中起始音 B♭(0) 则回到 1，否则清零。
 */
internal fun advancePuzzleProgress(
    currentProgress: Int,
    pressedNoteId: Int,
    targetOrder: List<Int> = SYDS_THEME_TARGET_ORDER,
): PuzzleStepOutcome {
    if (targetOrder.isEmpty()) return PuzzleStepOutcome(0, matched = false, solved = false)
    val expected = targetOrder.getOrNull(currentProgress)
    if (expected == pressedNoteId) {
        val next = currentProgress + 1
        return PuzzleStepOutcome(
            nextProgress = next,
            matched = true,
            solved = next >= targetOrder.size,
        )
    }
    val fallback = if (pressedNoteId == targetOrder.first()) 1 else 0
    return PuzzleStepOutcome(
        nextProgress = fallback,
        matched = false,
        solved = false,
    )
}

private data class SoundRipple(
    val id: Long,
    val color: Color,
    val createdAtSec: Float,
    val boost: Boolean = false,
)

/**
 * Pink Floyd《Wish You Were Here》(1975) 全屏彩蛋。
 *
 * 顶部仅留一个关闭键；中央呈现原版 1975 黑色封套上的 George Hardie 四元素机械握手圆标。
 * 底部五线谱每次打开会随机打乱四个音符的排布位置，按 Syd's Theme（B♭ - F - G - E）依次点亮攒满进度条后解锁：
 * 解锁后同步演奏《Shine On You Crazy Diamond》主歌旋律、逐句浮现四句致敬歌词，
 * 并在下方展示与演奏实时同步的动态滚动五线谱；演奏结束后进度条与五线谱淡出，呈现专辑平台链接。
 */
@OptIn(ExperimentalLayoutApi::class)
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
        val displayNotes = remember { shuffledPuzzleDisplayOrder().map { SYDS_THEME_NOTES[it] } }

        var elapsedSec by remember { mutableFloatStateOf(0f) }
        var sequenceProgress by remember { mutableIntStateOf(0) }
        var resonated by remember { mutableStateOf(false) }
        var revealedLines by remember { mutableIntStateOf(0) }
        var activeLyricLine by remember { mutableIntStateOf(0) }
        var activeNoteId by remember { mutableIntStateOf(-1) }
        var activeTint by remember { mutableStateOf(SYDS_THEME_NOTES[0].tint) }
        var performanceTimeMs by remember { mutableLongStateOf(0L) }
        var performanceFinished by remember { mutableStateOf(false) }

        val pulseEnergy = remember { Animatable(0f) }
        val resonanceEnergy = remember { Animatable(0f) }
        val progressFill = remember { Animatable(0f) }
        val wrongFlash = remember { Animatable(0f) }
        val ripples = remember { mutableStateListOf<SoundRipple>() }
        var nextRippleId by remember { mutableLongStateOf(1L) }

        fun emitPulse(tint: Color, boost: Boolean = false) {
            activeTint = tint
            if (!reducedMotion) {
                ripples.add(SoundRipple(nextRippleId++, tint, elapsedSec, boost = boost))
                if (ripples.size > 12) ripples.removeAt(0)
            }
            scope.launch {
                pulseEnergy.snapTo(if (boost) 1f else 0.85f)
                pulseEnergy.animateTo(0f, tween(if (reducedMotion) 0 else 820, easing = FastOutSlowInEasing))
            }
        }

        fun playNote(note: ShineOnNote) {
            // 演奏进行中屏蔽单音叠加，避免打断或干扰主旋律
            if (resonated && !performanceFinished) return
            activeNoteId = note.id
            val outcome = if (!resonated) advancePuzzleProgress(sequenceProgress, note.id) else null
            // 解谜最后一音缩短延音，避免 E4 余音与随后开场的 Gm 主歌叠在一起发乱
            val toneDuration = if (outcome?.solved == true) {
                1000
            } else {
                when (note.id) {
                    0 -> 2200
                    1 -> 1900
                    2 -> 1800
                    else -> 2200
                }
            }
            platform.playSynthTone(note.frequencyHz, durationMs = toneDuration)
            emitPulse(note.tint)

            if (outcome == null) return

            sequenceProgress = outcome.nextProgress
            val targetFill = (outcome.nextProgress.toFloat() / SYDS_THEME_TARGET_ORDER.size).coerceIn(0f, 1f)
            scope.launch {
                progressFill.animateTo(
                    targetValue = targetFill,
                    animationSpec = tween(if (reducedMotion) 0 else 280, easing = FastOutSlowInEasing),
                )
            }
            if (!outcome.matched) {
                scope.launch {
                    wrongFlash.snapTo(1f)
                    wrongFlash.animateTo(0f, tween(if (reducedMotion) 0 else 420, easing = FastOutSlowInEasing))
                }
            }
            if (outcome.solved) {
                resonated = true
                performanceFinished = false
                performanceTimeMs = 0L
                emitPulse(COLOR_GOLD, boost = true)
                scope.launch {
                    resonanceEnergy.snapTo(1f)
                    resonanceEnergy.animateTo(0.45f, tween(if (reducedMotion) 0 else 1800, easing = FastOutSlowInEasing))
                }
            }
        }

        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
        }

        // 解锁后单缓冲混音演奏、逐句高亮歌词与底部动态五线谱共享同一时钟；
        // 正常播完保留尾音自然收尾，仅在弹窗关闭取消时立即停音
        LaunchedEffect(resonated) {
            if (!resonated) return@LaunchedEffect
            performanceFinished = false
            performanceTimeMs = 0L
            activeLyricLine = 0
            // 后台线程预混整段复音 PCM（主旋律 + 双声部和声 + Gm→F#→Bb→Eb→Cm7→F 和弦铺底），
            // 同时自然留出解谜最后一音的余韵缓冲
            val pcm = withContext(Dispatchers.Default) {
                synthesizeShineOnScorePcm16(
                    notes = buildPerformanceSynthNotes(),
                    totalDurationMs = PERFORMANCE_TOTAL_MS,
                )
            }
            // 留足余韵让解谜最后一音 E4 自然收尾，再切入 Gm 主歌第一拍
            delay(1050L)

            val stopAudio = platform.playSynthPcm16(pcm)
            try {
                if (reducedMotion) {
                    revealedLines = SYDS_THEME_NOTES.size
                    activeLyricLine = SYDS_THEME_NOTES.size
                    delay(PERFORMANCE_TOTAL_MS)
                    performanceTimeMs = PERFORMANCE_TOTAL_MS
                    performanceFinished = true
                } else {
                    var startNanos = 0L
                    var nextNoteIdx = 0
                    while (performanceTimeMs < PERFORMANCE_TOTAL_MS) {
                        withFrameNanos { frameNanos ->
                            if (startNanos == 0L) startNanos = frameNanos
                            val nowMs = ((frameNanos - startNanos) / 1_000_000L).coerceAtMost(PERFORMANCE_TOTAL_MS)
                            performanceTimeMs = nowMs
                            while (nextNoteIdx < SHINE_ON_SCORE.size && SHINE_ON_SCORE[nextNoteIdx].timeMs <= nowMs) {
                                val note = SHINE_ON_SCORE[nextNoteIdx]
                                note.lyricLineIndex?.let { lineIdx ->
                                    activeLyricLine = lineIdx
                                    if (revealedLines < lineIdx) revealedLines = lineIdx
                                }
                                emitPulse(note.tint, boost = note.lyricLineIndex != null)
                                nextNoteIdx++
                            }
                        }
                    }
                    if (revealedLines < SYDS_THEME_NOTES.size) revealedLines = SYDS_THEME_NOTES.size
                    performanceFinished = true
                }
            } catch (cancel: CancellationException) {
                stopAudio()
                throw cancel
            }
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
                            playNote(displayNotes[0])
                            true
                        }
                        Key.Two, Key.S -> {
                            playNote(displayNotes[1])
                            true
                        }
                        Key.Three, Key.D -> {
                            playNote(displayNotes[2])
                            true
                        }
                        Key.Four, Key.F -> {
                            playNote(displayNotes[3])
                            true
                        }
                        else -> false
                    }
                },
        ) {
            // 主舞台：中央四元素机械握手圆标 + 中部歌词与解谜进度条 + 底部解谜/动态演奏五线谱
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(top = 52.dp, bottom = 24.dp, start = 24.dp, end = 24.dp),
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
                    val emblemDp = min(maxWidth, maxHeight).coerceAtMost(360.dp) * 0.88f
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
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
                                    color = COLOR_GOLD.copy(alpha = 0.28f + resonanceEnergy.value * 0.35f),
                                    radius = size.width * (252f / 560f),
                                    center = c,
                                    style = Stroke(width = 1.6f),
                                )
                            }
                        }
                    }
                }

                // 中部：解锁前展示解谜进度条，解锁后同步浮现四句致敬歌词
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SYDS_THEME_NOTES.forEachIndexed { idx, note ->
                        val visible = resonated && idx < revealedLines
                        val isCurrentLine = resonated && !performanceFinished && activeLyricLine == idx + 1
                        val isFinalPair = idx >= 2
                        Box(
                            modifier = Modifier.heightIn(min = if (isFinalPair) 24.dp else 21.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = visible,
                                enter = fadeIn(tween(if (reducedMotion) 0 else 280, easing = FastOutSlowInEasing)) +
                                    slideInVertically(tween(if (reducedMotion) 0 else 300, easing = FastOutSlowInEasing)) { it / 3 },
                            ) {
                                Text(
                                    text = note.lyricLine,
                                    color = when {
                                        isCurrentLine -> Color(0xFFFFF1CE)
                                        isFinalPair -> Color(0xFFF6E4BE).copy(alpha = if (performanceFinished) 0.92f else 0.72f)
                                        else -> Color.White.copy(alpha = if (performanceFinished) 0.78f else 0.56f)
                                    },
                                    fontSize = if (isFinalPair) 17.sp else 15.sp,
                                    fontFamily = FontFamily.Serif,
                                    fontStyle = FontStyle.Italic,
                                    fontWeight = if (isCurrentLine || isFinalPair) FontWeight.Medium else FontWeight.Normal,
                                    letterSpacing = 0.4.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }

                // 底部固定高度舞台：
                // - 解谜中：充能进度条 + 打乱的四音符五线谱
                // - 演奏中：金色满格进度条 + 动态滚动五线谱
                // - 演奏结束后：进度条与五线谱共同淡出，仅呈现专辑外链卡片
                val bottomStage = when {
                    !resonated -> 0
                    !performanceFinished -> 1
                    else -> 2
                }
                Crossfade(
                    targetState = bottomStage,
                    animationSpec = tween(if (reducedMotion) 0 else 700, easing = FastOutSlowInEasing),
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .heightIn(min = 122.dp),
                ) { stage ->
                    when (stage) {
                        0 -> {
                            val lockedNoteIds = remember(sequenceProgress) {
                                SYDS_THEME_TARGET_ORDER.take(sequenceProgress).toSet()
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(122.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                            ) {
                                PuzzleProgressBar(
                                    progress = progressFill.value,
                                    tint = activeTint,
                                    wrongFlash = wrongFlash.value,
                                    resonated = false,
                                    modifier = Modifier
                                        .fillMaxWidth(0.68f)
                                        .height(8.dp),
                                )
                                PuzzleStaffNotesBar(
                                    notes = displayNotes,
                                    activeNoteId = activeNoteId,
                                    pulse = pulseEnergy.value,
                                    lockedNoteIds = lockedNoteIds,
                                    onPlayNote = ::playNote,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .widthIn(max = 360.dp)
                                        .height(94.dp),
                                )
                            }
                        }
                        1 -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(122.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                            ) {
                                PuzzleProgressBar(
                                    progress = 1f,
                                    tint = COLOR_GOLD,
                                    wrongFlash = 0f,
                                    resonated = true,
                                    modifier = Modifier
                                        .fillMaxWidth(0.68f)
                                        .height(8.dp),
                                )
                                DynamicPerformanceStaff(
                                    score = SHINE_ON_SCORE,
                                    currentTimeMs = performanceTimeMs,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .widthIn(max = 420.dp)
                                        .height(104.dp),
                                )
                            }
                        }
                        else -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 122.dp)
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Album,
                                        contentDescription = null,
                                        tint = COLOR_GOLD.copy(alpha = 0.85f),
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "Wish You Were Here (1975) — Pink Floyd",
                                        color = Color(0xFFF6E4BE).copy(alpha = 0.88f),
                                        fontSize = 13.sp,
                                        letterSpacing = 0.5.sp,
                                        fontFamily = FontFamily.Serif,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    WYWH_ALBUM_LINKS.forEach { link ->
                                        val label = link.label()
                                        Surface(
                                            onClick = { platform.openUrl(link.url) },
                                            shape = CircleShape,
                                            color = COLOR_GOLD.copy(alpha = 0.10f),
                                            border = BorderStroke(1.dp, COLOR_GOLD.copy(alpha = 0.36f)),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = label,
                                                    color = Color(0xFFF6E4BE),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                                    contentDescription = label,
                                                    tint = COLOR_GOLD.copy(alpha = 0.80f),
                                                    modifier = Modifier.size(12.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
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
 * 四段式解谜充能进度条：按对随机顺序中的音符逐格推进，按错回退并轻微警示，攒满后化为常亮金线。
 */
@Composable
private fun PuzzleProgressBar(
    progress: Float,
    tint: Color,
    wrongFlash: Float,
    resonated: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val radius = CornerRadius(h * 0.5f, h * 0.5f)

        val trackColor = if (wrongFlash > 0.02f) {
            Color(0xFFD45A62).copy(alpha = 0.20f + wrongFlash * 0.25f)
        } else {
            Color.White.copy(alpha = 0.12f)
        }
        drawRoundRect(
            color = trackColor,
            topLeft = Offset.Zero,
            size = Size(w, h),
            cornerRadius = radius,
        )

        val clamped = progress.coerceIn(0f, 1f)
        if (clamped > 0.005f) {
            val fillW = (w * clamped).coerceAtLeast(h)
            val fillBrush = Brush.horizontalGradient(
                colors = if (resonated) {
                    listOf(COLOR_GOLD.copy(alpha = 0.75f), COLOR_GOLD, Color(0xFFFFF0C4))
                } else {
                    listOf(tint.copy(alpha = 0.65f), tint)
                },
                startX = 0f,
                endX = fillW,
            )
            drawRoundRect(
                brush = fillBrush,
                topLeft = Offset.Zero,
                size = Size(fillW, h),
                cornerRadius = radius,
            )
        }

        // 四等分细刻度，暗示需要连续命中四个音符
        for (tick in 1..3) {
            val tx = w * (tick / 4f)
            drawLine(
                color = Color(0xFF060709).copy(alpha = if (resonated) 0.28f else 0.72f),
                start = Offset(tx, 0f),
                end = Offset(tx, h),
                strokeWidth = 2f,
            )
        }
    }
}

/**
 * 解谜阶段的五线谱四音符交互条：
 * 不提前剧透下一个音符；仅点亮本次已按对锁定的音符，点击任意音符均可试听并推进解谜。
 */
@Composable
private fun PuzzleStaffNotesBar(
    notes: List<ShineOnNote>,
    activeNoteId: Int,
    pulse: Float,
    lockedNoteIds: Set<Int>,
    onPlayNote: (ShineOnNote) -> Unit,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier.pointerInput(notes) {
            detectTapGestures { tap ->
                if (size.width <= 0 || notes.isEmpty()) return@detectTapGestures
                val colWidth = size.width / notes.size.toFloat()
                val idx = (tap.x / colWidth).toInt().coerceIn(0, notes.lastIndex)
                onPlayNote(notes[idx])
            }
        },
    ) {
        val w = size.width
        val h = size.height
        val staffTop = h * 0.24f
        val staffBottom = h * 0.76f
        val lineGap = (staffBottom - staffTop) / 4f

        drawStaffLines(w, staffTop, lineGap)

        val colWidth = w / notes.size.coerceAtLeast(1).toFloat()
        val headRx = (lineGap * 0.66f).coerceIn(7f, 12f)
        val headRy = headRx * 0.72f
        val stemHeight = lineGap * 2.55f

        notes.forEachIndexed { idx, note ->
            val cx = colWidth * (idx + 0.5f)
            val cy = staffTop + note.staffSlot * lineGap
            val isActive = activeNoteId == note.id && pulse > 0.05f
            val isLocked = note.id in lockedNoteIds

            val noteColor = when {
                isActive -> note.tint
                isLocked -> note.tint.copy(alpha = 0.92f)
                else -> Color.White.copy(alpha = 0.56f)
            }

            if (isActive || isLocked) {
                val glowAlpha = if (isActive) 0.42f * pulse else 0.16f
                val glowR = headRx * (if (isActive) 3.4f + pulse * 1.4f else 2.4f)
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

            drawMusicNote(
                cx = cx,
                cy = cy,
                headRx = headRx,
                headRy = headRy,
                stemHeight = stemHeight,
                stemUp = note.staffSlot >= 2.0f,
                hasFlat = note.hasFlat,
                color = noteColor,
            )
        }
    }
}

/**
 * 解锁后的动态滚动五线谱：
 * 高音谱号 + 实时金色演奏指针 + 随旋律从右向左滑过的真实音高音符（含下加线与降号），
 * 经过指针时同步绽放光晕。
 */
@Composable
private fun DynamicPerformanceStaff(
    score: List<ShineOnScoreNote>,
    currentTimeMs: Long,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val staffTop = h * 0.20f
        val staffBottom = h * 0.66f
        val lineGap = (staffBottom - staffTop) / 4f
        val halfStep = lineGap * 0.5f

        drawStaffLines(w, staffTop, lineGap)
        drawMinimalTrebleClef(
            x = w * 0.085f,
            staffTop = staffTop,
            lineGap = lineGap,
            color = COLOR_GOLD.copy(alpha = 0.55f),
        )

        val playheadX = w * 0.28f
        val pxPerMs = w / 4200f
        val headRx = (lineGap * 0.62f).coerceIn(5.5f, 10.5f)
        val headRy = headRx * 0.72f
        val stemHeight = lineGap * 2.45f

        // 检查当前是否正有音符经过指针，驱动指针微光
        var activeAtPlayhead: ShineOnScoreNote? = null
        for (note in score) {
            if (currentTimeMs in note.timeMs..(note.timeMs + note.durationMs)) {
                activeAtPlayhead = note
            }
        }

        // 金色演奏指针竖线
        val playheadTint = activeAtPlayhead?.tint ?: COLOR_GOLD
        drawLine(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color.Transparent,
                    playheadTint.copy(alpha = if (activeAtPlayhead != null) 0.72f else 0.34f),
                    Color.Transparent,
                ),
                startY = staffTop - lineGap * 0.9f,
                endY = staffBottom + lineGap * 2.2f,
            ),
            start = Offset(playheadX, staffTop - lineGap * 0.9f),
            end = Offset(playheadX, staffBottom + lineGap * 2.2f),
            strokeWidth = if (activeAtPlayhead != null) 2.2f else 1.4f,
            cap = StrokeCap.Round,
        )

        for (note in score) {
            val deltaMs = note.timeMs - currentTimeMs
            val cx = playheadX + deltaMs * pxPerMs
            if (cx < -headRx * 4f || cx > w + headRx * 4f) continue

            val cy = staffTop + note.staffStep * halfStep
            val isSounding = currentTimeMs in note.timeMs..(note.timeMs + note.durationMs)
            val isPast = currentTimeMs > note.timeMs + note.durationMs

            // 左右边缘渐隐，融入黑色背景
            val edgeFade = (minOf(cx / (w * 0.14f), (w - cx) / (w * 0.14f))).coerceIn(0f, 1f)
            val baseAlpha = when {
                isSounding -> 1f
                isPast -> 0.44f
                else -> 0.76f
            } * edgeFade

            val noteColor = when {
                isSounding -> note.tint.copy(alpha = baseAlpha)
                isPast -> note.tint.copy(alpha = baseAlpha)
                else -> Color.White.copy(alpha = baseAlpha)
            }

            // 下加线（C4 = 10f，A3 = 12f）
            if (note.staffStep >= 10f) {
                var ledgerStep = 10f
                while (ledgerStep <= note.staffStep + 0.01f) {
                    val ly = staffTop + ledgerStep * halfStep
                    drawLine(
                        color = Color.White.copy(alpha = 0.34f * edgeFade),
                        start = Offset(cx - headRx * 1.55f, ly),
                        end = Offset(cx + headRx * 1.55f, ly),
                        strokeWidth = 1.2f,
                        cap = StrokeCap.Round,
                    )
                    ledgerStep += 2f
                }
            }

            if (isSounding) {
                val sustainProgress = ((currentTimeMs - note.timeMs).toFloat() / note.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
                val glowStrength = (1f - sustainProgress * 0.75f).coerceIn(0.2f, 1f)
                val glowR = headRx * (2.6f + glowStrength * 1.6f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(note.tint.copy(alpha = 0.52f * glowStrength * edgeFade), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = glowR,
                    ),
                    radius = glowR,
                    center = Offset(cx, cy),
                )
            }

            val scaleBoost = if (isSounding) 1.14f else 1f
            drawMusicNote(
                cx = cx,
                cy = cy,
                headRx = headRx * scaleBoost,
                headRy = headRy * scaleBoost,
                stemHeight = stemHeight,
                stemUp = note.staffStep >= 4f,
                hasFlat = note.hasFlat,
                color = noteColor,
            )
        }
    }
}

private fun DrawScope.drawStaffLines(width: Float, staffTop: Float, lineGap: Float) {
    val staffBrush = Brush.horizontalGradient(
        colors = listOf(
            Color.Transparent,
            Color.White.copy(alpha = 0.18f),
            Color.White.copy(alpha = 0.24f),
            Color.White.copy(alpha = 0.18f),
            Color.Transparent,
        ),
    )
    for (i in 0..4) {
        val y = staffTop + i * lineGap
        drawLine(
            brush = staffBrush,
            start = Offset(0f, y),
            end = Offset(width, y),
            strokeWidth = 1.1f,
        )
    }
}

/** 极简矢量高音谱号（不依赖系统音乐字体，跨平台无缺字）。 */
private fun DrawScope.drawMinimalTrebleClef(x: Float, staffTop: Float, lineGap: Float, color: Color) {
    val gLineY = staffTop + 3f * lineGap
    val clefPath = Path().apply {
        moveTo(x + lineGap * 0.15f, gLineY + lineGap * 0.15f)
        cubicTo(
            x - lineGap * 0.65f, gLineY + lineGap * 0.05f,
            x - lineGap * 0.55f, gLineY - lineGap * 0.95f,
            x + lineGap * 0.18f, gLineY - lineGap * 0.85f,
        )
        cubicTo(
            x + lineGap * 0.82f, gLineY - lineGap * 0.72f,
            x + lineGap * 0.75f, gLineY + lineGap * 0.75f,
            x - lineGap * 0.12f, gLineY + lineGap * 0.78f,
        )
        cubicTo(
            x - lineGap * 0.95f, gLineY + lineGap * 0.75f,
            x - lineGap * 0.72f, staffTop + lineGap * 0.75f,
            x + lineGap * 0.22f, staffTop - lineGap * 0.35f,
        )
        cubicTo(
            x + lineGap * 0.62f, staffTop - lineGap * 0.85f,
            x + lineGap * 0.10f, staffTop - lineGap * 1.15f,
            x - lineGap * 0.06f, staffTop - lineGap * 0.45f,
        )
        lineTo(x + lineGap * 0.08f, staffTop + 4.75f * lineGap)
        cubicTo(
            x + lineGap * 0.12f, staffTop + 5.25f * lineGap,
            x - lineGap * 0.42f, staffTop + 5.30f * lineGap,
            x - lineGap * 0.46f, staffTop + 4.88f * lineGap,
        )
    }
    drawPath(
        path = clefPath,
        color = color,
        style = Stroke(width = 1.6f, cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawMusicNote(
    cx: Float,
    cy: Float,
    headRx: Float,
    headRy: Float,
    stemHeight: Float,
    stemUp: Boolean,
    hasFlat: Boolean,
    color: Color,
) {
    if (hasFlat) {
        val fx = cx - headRx * 1.95f
        val flatTop = cy - headRy * 2.2f
        val flatBot = cy + headRy * 0.75f
        drawLine(
            color = color,
            start = Offset(fx, flatTop),
            end = Offset(fx, flatBot),
            strokeWidth = 1.7f,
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
        drawPath(belly, color = color, style = Stroke(width = 1.6f, cap = StrokeCap.Round))
    }

    val stemX = if (stemUp) cx + headRx * 0.86f else cx - headRx * 0.86f
    val stemEndY = if (stemUp) cy - stemHeight else cy + stemHeight
    drawLine(
        color = color,
        start = Offset(stemX, cy),
        end = Offset(stemX, stemEndY),
        strokeWidth = 1.9f,
        cap = StrokeCap.Round,
    )

    rotate(degrees = -22f, pivot = Offset(cx, cy)) {
        drawOval(
            color = color,
            topLeft = Offset(cx - headRx, cy - headRy),
            size = Size(headRx * 2f, headRy * 2f),
        )
    }
}
