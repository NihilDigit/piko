package dev.piko.ui.screens.player

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.annotation.RequiresApi
import dev.piko.shared.media.player.VideoZoom

/**
 * 把双指缩放直接作用到 SurfaceView 的 SurfaceControl 上，而不是逐帧改 mpv 的
 * `video-zoom` / `video-pan-*`。
 *
 * mpv 的画面变换只在输出新视频帧时生效，播放 24fps 影片时拖动会按视频帧率一顿一顿；
 * SurfaceControl 的缩放与位移由系统合成器在每次屏幕刷新时应用，和视频帧率解耦，拖动与缩放才能跟手。
 * 仅在 Android 13（API 33）及以上可用，旧系统仍回退到 [MpvPlaybackBackend] 的 mpv 属性实现。
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class VideoZoomSurfaceTransform {
    private var surfaceView: SurfaceView? = null
    private var transaction: SurfaceControl.Transaction? = null
    @Volatile private var lastZoom: VideoZoom = VideoZoom.Reset

    private val handler = Handler(Looper.getMainLooper())
    private var pendingZoom: VideoZoom? = null
    private var drainScheduled = false

    private val drain = Runnable {
        drainScheduled = false
        val next = pendingZoom
        pendingZoom = null
        if (next != null) applyNow(next)
    }

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyNow(lastZoom)
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = applyNow(lastZoom)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = applyNow(lastZoom)
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
    }

    val isReady: Boolean
        get() = surfaceView != null

    fun attach(view: SurfaceView) {
        if (surfaceView === view) return
        detach()
        surfaceView = view
        view.addOnLayoutChangeListener(layoutListener)
        view.holder.addCallback(surfaceCallback)
        applyNow(lastZoom)
    }

    fun detach() {
        val view = surfaceView ?: return
        applyNow(VideoZoom.Reset)
        view.removeOnLayoutChangeListener(layoutListener)
        runCatching { view.holder.removeCallback(surfaceCallback) }
        surfaceView = null
        pendingZoom = null
        handler.removeCallbacks(drain)
        drainScheduled = false
        transaction?.close()
        transaction = null
    }

    fun apply(zoom: VideoZoom) {
        lastZoom = zoom
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyNow(zoom)
        } else {
            pendingZoom = zoom
            if (!drainScheduled) {
                drainScheduled = true
                handler.post(drain)
            }
        }
    }

    private fun applyNow(zoom: VideoZoom) {
        val view = surfaceView ?: return
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        if (width <= 0f || height <= 0f) return
        // Surface 正在销毁/重建的瞬间可能拿不到句柄，或事务已失效；下一帧布局或 surfaceCreated 会再补一次
        runCatching {
            val surfaceControl = view.surfaceControl ?: return
            val location = IntArray(2)
            view.getLocationInWindow(location)
            val scale = zoom.scale
            // setScale 以图层左上角为原点，按图层中心缩放需要同步修正位置，再叠加以视口为 1 的平移量
            val left = location[0] + width * (1f - scale) * 0.5f + zoom.panX * width
            val top = location[1] + height * (1f - scale) * 0.5f + zoom.panY * height
            val current = transaction ?: SurfaceControl.Transaction().also { transaction = it }
            current.setScale(surfaceControl, scale, scale)
            current.setPosition(surfaceControl, left, top)
            current.apply()
        }
    }
}
