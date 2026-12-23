package dev.piko.ui.screens.library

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk

/**
 * 作品海报封面：有封面时严格经 [SpoilerThumbnail] 渲染以遵循防窥模糊模式；
 * 未刮削合集有缩略图时回退为 2x2 拼贴画，无图时渲染克制的 tonal 占位卡。
 */
@Composable
fun LibraryPosterArtwork(
    title: String,
    posterUrl: Any?,
    collageThumbnails: List<Any>,
    isUnscrapedCollection: Boolean,
    videoCount: Int,
    imageCount: Int,
    isSpoilerBlurred: Boolean,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    stableId: String? = null,
) {
    val isEInk = LocalAppearance.current.isEInk
    var posterFailed by remember(posterUrl) { mutableStateOf(false) }
    val activePoster = posterUrl?.takeUnless { posterFailed }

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
            activePoster != null -> {
                SpoilerThumbnail(
                    model = activePoster,
                    isBlurred = isSpoilerBlurred,
                    blur = PosterSpoilerBlur,
                    showBlurIcon = true,
                    onError = { posterFailed = true },
                    stableId = stableId,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            isUnscrapedCollection && collageThumbnails.isNotEmpty() -> {
                CollectionCollageArtwork(
                    thumbnails = collageThumbnails,
                    videoCount = videoCount,
                    imageCount = imageCount,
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
 */
@Composable
fun CollectionCollageArtwork(
    thumbnails: List<Any>,
    videoCount: Int,
    imageCount: Int,
    isSpoilerBlurred: Boolean,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val tiles = remember(thumbnails) { thumbnails.take(4) }
    val countParts = remember(videoCount, imageCount) { formatCollectionMediaParts(videoCount, imageCount) }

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

        if (countParts.isNotEmpty()) {
            Surface(
                color = if (isEInk) Color.White else Color.Black.copy(alpha = 0.68f),
                contentColor = if (isEInk) Color.Black else Color.White,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .then(
                        if (isEInk) {
                            Modifier.border(1.dp, Color.Black, RoundedCornerShape(8.dp))
                        } else {
                            Modifier
                        },
                    ),
            ) {
                MetaRow(
                    parts = countParts,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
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
                            0f to fadeToColor.copy(alpha = 0.28f),
                            0.55f to fadeToColor.copy(alpha = 0.72f),
                            1f to fadeToColor,
                        ),
                    ),
            )
        }
    }
}
