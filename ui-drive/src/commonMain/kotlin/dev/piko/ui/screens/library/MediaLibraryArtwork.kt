package dev.piko.ui.screens.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.isEInk
import kotlinx.coroutines.delay

private const val MAX_PRIMARY_RETRIES = 2
private const val MAX_FALLBACK_RETRIES = 1
private val RETRY_BACKOFF_MS = longArrayOf(1_500L, 3_500L)

/**
 * 作品自适应封面：按 [LibraryArtworkSpec] 依次尝试主图与备用图，严格经 [SpoilerThumbnail] 渲染以遵循防窥模糊模式；
 * 遇到代理限流或瞬时 5xx/超时时自动退避重试，避免单次瞬时失败永久锁死为占位卡；
 * 未刮削合集有缩略图时回退为 2x2 拼贴画，无图时渲染克制的 tonal 占位卡。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LibraryPosterArtwork(
    title: String,
    primaryUrl: Any?,
    fallbackUrl: Any? = null,
    collageThumbnails: List<Any>,
    isUnscrapedCollection: Boolean,
    isSpoilerBlurred: Boolean,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    stableId: String? = null,
    onAspectRatio: ((Float) -> Unit)? = null,
    revealAfterAspectRatio: Boolean = false,
    alreadyKnownAspectRatio: Boolean = false,
) {
    val isEInk = LocalAppearance.current.isEInk
    val reducedMotion = LocalPikoMotion.current.reduced
    var primaryFailed by remember(primaryUrl) { mutableStateOf(false) }
    var fallbackFailed by remember(fallbackUrl) { mutableStateOf(false) }
    var primaryAttempt by remember(primaryUrl) { mutableIntStateOf(0) }
    var fallbackAttempt by remember(fallbackUrl) { mutableIntStateOf(0) }
    var retryPending by remember(primaryUrl, fallbackUrl) { mutableStateOf(false) }
    var aspectRatioReady by remember(primaryUrl, fallbackUrl) { mutableStateOf(alreadyKnownAspectRatio) }
    if (alreadyKnownAspectRatio && !aspectRatioReady) {
        aspectRatioReady = true
    }

    val activeModel = when {
        primaryUrl != null && !primaryFailed -> primaryUrl
        fallbackUrl != null && !fallbackFailed -> fallbackUrl
        else -> null
    }
    val usingPrimary = activeModel != null && activeModel == primaryUrl && !primaryFailed
    val activeAttempt = if (usingPrimary) primaryAttempt else fallbackAttempt
    val activeStableId = when {
        stableId == null -> null
        usingPrimary -> stableId
        else -> "$stableId:fallback"
    }
    val shouldReveal = !revealAfterAspectRatio || aspectRatioReady
    val revealAlpha by animateFloatAsState(
        targetValue = if (shouldReveal) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "libraryPosterRevealAlpha",
    )
    val effectiveAlpha = if (reducedMotion) {
        if (shouldReveal) 1f else 0f
    } else {
        revealAlpha
    }

    LaunchedEffect(activeModel, activeAttempt, retryPending) {
        if (!retryPending || activeModel == null) return@LaunchedEffect
        val backoff = RETRY_BACKOFF_MS.getOrElse(activeAttempt) { RETRY_BACKOFF_MS.last() }
        delay(backoff)
        if (usingPrimary) {
            primaryAttempt += 1
        } else {
            fallbackAttempt += 1
        }
        retryPending = false
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(
                if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh,
            )
            .then(
                if (isEInk) Modifier.border(1.dp, MaterialTheme.colorScheme.outline, shape) else Modifier,
            ),
    ) {
        when {
            activeModel != null && !retryPending -> {
                key(activeModel, activeAttempt) {
                    SpoilerThumbnail(
                        model = activeModel,
                        isBlurred = isSpoilerBlurred,
                        blur = PosterSpoilerBlur,
                        showBlurIcon = true,
                        onAspectRatio = { ratio ->
                            onAspectRatio?.invoke(ratio)
                            if (!aspectRatioReady) {
                                aspectRatioReady = true
                            }
                        },
                        onError = {
                            if (usingPrimary) {
                                if (primaryAttempt < MAX_PRIMARY_RETRIES) {
                                    retryPending = true
                                } else {
                                    primaryFailed = true
                                }
                            } else {
                                if (fallbackAttempt < MAX_FALLBACK_RETRIES) {
                                    retryPending = true
                                } else {
                                    fallbackFailed = true
                                }
                            }
                        },
                        stableId = activeStableId,
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(effectiveAlpha),
                    )
                }
            }
            activeModel != null && retryPending -> {
                // Keep neutral tonal container during brief backoff instead of flashing fallback icon.
            }
            isUnscrapedCollection && collageThumbnails.isNotEmpty() -> {
                CollectionCollageArtwork(
                    thumbnails = collageThumbnails,
                    isSpoilerBlurred = isSpoilerBlurred,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            else -> {
                PosterFallbackPlaceholder(
                    title = title,
                    isCollection = isUnscrapedCollection,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * 未刮削合集的 2x2 缩略图拼贴组件，所有格位均严格通过 [SpoilerThumbnail] 渲染以遵循防窥模式。
 * 视/图数量统一由外层卡片副标题与详情页元数据呈现，不在此重复叠加角标。
 */
@Composable
fun CollectionCollageArtwork(
    thumbnails: List<Any>,
    isSpoilerBlurred: Boolean,
    modifier: Modifier = Modifier,
) {
    val tiles = remember(thumbnails) { thumbnails.take(4) }

    Box(modifier = modifier) {
        if (tiles.size == 1) {
            SpoilerThumbnail(
                model = tiles[0],
                isBlurred = isSpoilerBlurred,
                blur = PosterSpoilerBlur,
                showBlurIcon = true,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    CollageTile(
                        model = tiles.getOrNull(0),
                        isSpoilerBlurred = isSpoilerBlurred,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    CollageTile(
                        model = tiles.getOrNull(1),
                        isSpoilerBlurred = isSpoilerBlurred,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                if (tiles.size > 2) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        CollageTile(
                            model = tiles.getOrNull(2),
                            isSpoilerBlurred = isSpoilerBlurred,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                        CollageTile(
                            model = tiles.getOrNull(3),
                            isSpoilerBlurred = isSpoilerBlurred,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollageTile(
    model: Any?,
    isSpoilerBlurred: Boolean,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    Box(
        modifier = modifier.background(
            if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHighest,
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (model != null) {
            SpoilerThumbnail(
                model = model,
                isBlurred = isSpoilerBlurred,
                blur = PosterSpoilerBlur,
                showBlurIcon = false,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Outlined.PhotoLibrary,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun PosterFallbackPlaceholder(
    title: String,
    isCollection: Boolean,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    Column(
        modifier = modifier.padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = if (isCollection) Icons.Outlined.PhotoLibrary else Icons.Outlined.Movie,
            contentDescription = null,
            tint = if (isEInk) Color.Black else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(36.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = if (isEInk) Color.Black else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/**
 * 作品详情页 Hero 背景图：严格遵循防窥模糊模式，并在底部与界面底面自然过渡。
 */
@Composable
fun LibraryBackdropArtwork(
    backdropUrl: Any?,
    isSpoilerBlurred: Boolean,
    fadeToColor: Color,
    modifier: Modifier = Modifier,
    stableId: String? = null,
) {
    val isEInk = LocalAppearance.current.isEInk
    var failed by remember(backdropUrl) { mutableStateOf(false) }
    val activeBackdrop = backdropUrl?.takeUnless { failed }

    Box(modifier = modifier.background(fadeToColor)) {
        if (!isEInk && activeBackdrop != null) {
            SpoilerThumbnail(
                model = activeBackdrop,
                isBlurred = isSpoilerBlurred,
                blur = PosterSpoilerBlur,
                showBlurIcon = false,
                onError = { failed = true },
                stableId = stableId,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to fadeToColor.copy(alpha = 0.24f),
                            0.5f to fadeToColor.copy(alpha = 0.68f),
                            1f to fadeToColor,
                        ),
                    ),
            )
        }
    }
}
