package dev.piko.shared.media.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoZoomTest {
    @Test
    fun fitContentKeepsLetterboxInViewportDirection() {
        // 竖屏窗口（1080x2400）播放 16:9：宽度铺满，上下留黑边
        val rect = videoContentRect(
            aspectRatio = PlayerAspectRatio.Fit,
            videoAspect = 16f / 9f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
        )
        assertEquals(1f, rect?.widthFraction)
        assertEquals((1080f / 2400f) / (16f / 9f), rect?.heightFraction)
    }

    @Test
    fun cropContentFillsViewportAndCropsTheOtherAxis() {
        val rect = videoContentRect(
            aspectRatio = PlayerAspectRatio.Crop,
            videoAspect = 16f / 9f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
        )
        assertEquals(1f, rect?.heightFraction)
        assertEquals((16f / 9f) / (1080f / 2400f), rect?.widthFraction)
    }

    @Test
    fun regionCropContentUsesInverseOfRegionSize() {
        val rect = videoContentRect(
            aspectRatio = PlayerAspectRatio.RegionCrop,
            videoAspect = 16f / 9f,
            viewportWidth = 1000f,
            viewportHeight = 500f,
            cropRegion = VideoCropRegion(left = 0.2f, top = 0.25f, right = 0.7f, bottom = 0.75f),
        )
        assertEquals(2f, rect?.widthFraction)
        assertEquals(2f, rect?.heightFraction)
    }

    @Test
    fun stretchAndUnknownAspectDisableZoom() {
        assertNull(
            videoContentRect(
                aspectRatio = PlayerAspectRatio.Stretch,
                videoAspect = 16f / 9f,
                viewportWidth = 1000f,
                viewportHeight = 500f,
            ),
        )
        assertNull(
            videoContentRect(
                aspectRatio = PlayerAspectRatio.Fit,
                videoAspect = null,
                viewportWidth = 1000f,
                viewportHeight = 500f,
            ),
        )
    }

    @Test
    fun pinchKeepsTheFocusedPointUnderTheFingers() {
        val content = VideoContentRect(1f, 1f)
        val zoom = VideoZoom(scale = 1f).transformedBy(
            previousCentroidX = 0.2f,
            previousCentroidY = -0.1f,
            centroidX = 0.2f,
            centroidY = -0.1f,
            scaleRatio = 2f,
            content = content,
        )
        assertEquals(2f, zoom.scale)
        // 焦点处的画面点两次变换后仍落在同一屏幕位置：point = pan + scale * u
        val ux = (0.2f - 0f) / 1f
        val uy = (-0.1f - 0f) / 1f
        assertEquals(0.2f, zoom.panX + zoom.scale * ux, 0.0001f)
        assertEquals(-0.1f, zoom.panY + zoom.scale * uy, 0.0001f)
    }

    @Test
    fun twoFingerDragPansWithoutChangingScale() {
        val zoom = VideoZoom(scale = 2f).transformedBy(
            previousCentroidX = 0f,
            previousCentroidY = 0f,
            centroidX = 0.1f,
            centroidY = 0.05f,
            scaleRatio = 1f,
            content = VideoContentRect(1f, 1f),
        )
        assertEquals(2f, zoom.scale)
        assertEquals(0.1f, zoom.panX, 0.0001f)
        assertEquals(0.05f, zoom.panY, 0.0001f)
    }

    @Test
    fun panIsClampedToKeepContentCoveringTheViewport() {
        val content = VideoContentRect(1f, 1f)
        val zoom = VideoZoom(scale = 1.5f).pannedBy(dx = 1f, dy = -1f, content = content)
        assertEquals(0.25f, zoom.panX, 0.0001f)
        assertEquals(-0.25f, zoom.panY, 0.0001f)
    }

    @Test
    fun letterboxedAxisStaysCentered() {
        // 4:3 画面放进 16:9 视口：高度铺满，宽度留黑边；放大不足以填满宽度前不许横向平移
        val content = VideoContentRect(widthFraction = 0.75f, heightFraction = 1f)
        val zoom = VideoZoom(scale = 1.2f).pannedBy(dx = 1f, dy = 1f, content = content)
        assertEquals(0f, zoom.panX, 0.0001f)
        assertEquals(0.1f, zoom.panY, 0.0001f)
    }

    @Test
    fun croppedSurfaceClampsContentToViewport() {
        // SurfaceControl 变换的是裁切后的 1x1 画面：Crop 在原画路径可平移到裁掉的部分，
        // 到了 Surface 路径必须按视口收敛，否则会把画面拖出屏幕露黑底
        val crop = videoContentRect(
            aspectRatio = PlayerAspectRatio.Crop,
            videoAspect = 16f / 9f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
        )!!
        assertTrue(crop.widthFraction > 1f)
        val bounded = VideoZoom(scale = 1.2f).pannedBy(dx = 1f, dy = 0f, content = crop.clampedToViewport())
        assertEquals(0.1f, bounded.panX, 0.0001f)

        val region = videoContentRect(
            aspectRatio = PlayerAspectRatio.RegionCrop,
            videoAspect = 16f / 9f,
            viewportWidth = 1000f,
            viewportHeight = 500f,
            cropRegion = VideoCropRegion(left = 0.25f, top = 0.25f, right = 0.75f, bottom = 0.75f),
        )!!
        assertEquals(1f, region.clampedToViewport().widthFraction, 0.0001f)
        assertEquals(1f, region.clampedToViewport().heightFraction, 0.0001f)
    }

    @Test
    fun resetZoomCannotPan() {
        val zoom = VideoZoom(scale = 1f).pannedBy(dx = 0.4f, dy = -0.4f, content = VideoContentRect(1f, 1f))
        assertTrue(!zoom.isZoomed)
        assertEquals(0f, zoom.panX)
        assertEquals(0f, zoom.panY)
    }

    @Test
    fun invalidInputIsSanitized() {
        val zoom = VideoZoom(scale = Float.NaN, panX = Float.POSITIVE_INFINITY).sanitized()
        assertEquals(VideoZoom.MIN_SCALE, zoom.scale)
        assertEquals(0f, zoom.panX)
        assertEquals(0f, zoom.panY)
        assertEquals(VideoZoom.MAX_SCALE, VideoZoom(scale = 100f).sanitized().scale)
    }
}
