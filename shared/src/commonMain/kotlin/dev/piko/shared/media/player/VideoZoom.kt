package dev.piko.shared.media.player

import androidx.compose.runtime.Immutable

/**
 * 双指缩放后的画面状态。
 *
 * [scale] 以「适应屏幕」时的画面大小为 1；[panX]/[panY] 是画面相对视口中心的位移，
 * 以视口宽高为 1，正值表示画面向右、向下移动。平移量按画面基础尺寸与缩放倍数钳制，
 * 缩放到 1 倍时强制归零，避免画面在原始状态下被拖出黑边。
 */
@Immutable
data class VideoZoom(
    val scale: Float = MIN_SCALE,
    val panX: Float = 0f,
    val panY: Float = 0f,
) {
    /** 是否已偏离原始画面，控件据此显示还原入口。 */
    val isZoomed: Boolean
        get() = scale > MIN_SCALE + EPSILON || panX != 0f || panY != 0f

    fun sanitized(): VideoZoom = VideoZoom(
        scale = scale.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: MIN_SCALE,
        panX = panX.takeIf { it.isFinite() } ?: 0f,
        panY = panY.takeIf { it.isFinite() } ?: 0f,
    )

    /**
     * 把平移量钳制在画面仍能盖住视口的范围内。画面在某个方向仍小于视口时（如竖屏播放横屏视频），
     * 该方向不允许平移，始终居中。
     */
    fun clampedTo(content: VideoContentRect?): VideoZoom {
        val safe = sanitized()
        if (content == null || safe.scale <= MIN_SCALE + EPSILON) {
            return VideoZoom(safe.scale)
        }
        val maxPanX = ((content.widthFraction * safe.scale - 1f) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((content.heightFraction * safe.scale - 1f) * 0.5f).coerceAtLeast(0f)
        return VideoZoom(
            scale = safe.scale,
            panX = safe.panX.coerceIn(-maxPanX, maxPanX),
            panY = safe.panY.coerceIn(-maxPanY, maxPanY),
        )
    }

    /**
     * 双指变换的一步：按住两指的中点缩放，同时跟随两指整体拖动。
     * 传入的坐标都已换算成相对视口中心的归一化位移。
     */
    fun transformedBy(
        previousCentroidX: Float,
        previousCentroidY: Float,
        centroidX: Float,
        centroidY: Float,
        scaleRatio: Float,
        content: VideoContentRect,
    ): VideoZoom {
        val ratio = scaleRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        val nextScale = (scale * ratio).coerceIn(MIN_SCALE, MAX_SCALE)
        val applied = if (scale > 0f) nextScale / scale else 1f
        return VideoZoom(
            scale = nextScale,
            panX = centroidX - applied * (previousCentroidX - panX),
            panY = centroidY - applied * (previousCentroidY - panY),
        ).clampedTo(content)
    }

    /** 单指拖动平移的一步，[dx]/[dy] 以视口宽高为 1。 */
    fun pannedBy(dx: Float, dy: Float, content: VideoContentRect): VideoZoom =
        VideoZoom(scale = scale, panX = panX + dx, panY = panY + dy).clampedTo(content)

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f

        private const val EPSILON = 0.001f

        val Reset = VideoZoom()
    }
}

/**
 * 画面在视口中的基础尺寸（相对视口），由画面比例模式与视频宽高比决定，用来计算平移边界与缩放锚点。
 * 宽或高大于 1 表示该方向有画面被裁掉；小于 1 表示该方向留有黑边。
 */
@Immutable
data class VideoContentRect(
    val widthFraction: Float,
    val heightFraction: Float,
) {
    /**
     * 收敛到视口本身。SurfaceControl 变换的对象是已经裁切过的 1×1 画面，
     * Crop / RegionCrop 被裁掉的部分不在缓冲区里，平移边界不能再按大于 1 的内容尺寸计算。
     */
    fun clampedToViewport(): VideoContentRect = VideoContentRect(
        widthFraction = widthFraction.coerceAtMost(1f),
        heightFraction = heightFraction.coerceAtMost(1f),
    )
}

/**
 * 计算当前画面比例模式下画面相对视口的尺寸。
 *
 * [PlayerAspectRatio.Stretch] 禁用平移（mpv 在 `keepaspect=no` 时不做缩放平移），返回 null 表示不支持双指缩放。
 */
fun videoContentRect(
    aspectRatio: PlayerAspectRatio?,
    videoAspect: Float?,
    viewportWidth: Float,
    viewportHeight: Float,
    cropRegion: VideoCropRegion? = null,
): VideoContentRect? {
    if (!(viewportWidth > 0f) || !(viewportHeight > 0f)) return null
    val video = videoAspect?.takeIf { it.isFinite() && it > 0f } ?: return null
    val viewport = viewportWidth / viewportHeight
    return when (aspectRatio) {
        PlayerAspectRatio.Crop -> if (video >= viewport) {
            VideoContentRect(widthFraction = video / viewport, heightFraction = 1f)
        } else {
            VideoContentRect(widthFraction = 1f, heightFraction = viewport / video)
        }
        PlayerAspectRatio.Stretch -> null
        PlayerAspectRatio.RegionCrop -> {
            val region = cropRegion ?: return null
            VideoContentRect(
                widthFraction = 1f / region.width,
                heightFraction = 1f / region.height,
            )
        }
        PlayerAspectRatio.Fit, null -> if (video >= viewport) {
            VideoContentRect(widthFraction = 1f, heightFraction = viewport / video)
        } else {
            VideoContentRect(widthFraction = video / viewport, heightFraction = 1f)
        }
    }
}
