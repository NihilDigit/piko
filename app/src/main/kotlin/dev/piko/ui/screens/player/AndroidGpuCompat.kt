package dev.piko.ui.screens.player

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build

/**
 * Android 端 libmpv OpenGL ES 渲染兼容判定。
 *
 * Android 10（API 29）及以下搭载 ARM Mali 驱动（mali_kbase）的机型在 `vo=gpu` 下易触发
 * FBO 与着色器黑屏（mpv-android #292），默认启用 `gpu-dumb-mode=yes` 改用直出渲染，
 * 同时允许用户在设置页手动切换。Android 11+ 与非 Mali GPU（如高通 Adreno）默认关闭，
 * 以保留完整 HDR 色调映射与缩放管线。
 */
internal object AndroidGpuCompat {
    fun shouldDefaultEnableRenderCompat(
        sdkInt: Int = Build.VERSION.SDK_INT,
        glRenderer: String? = if (sdkInt <= Build.VERSION_CODES.Q) queryGlRenderer() else null,
    ): Boolean {
        if (sdkInt > Build.VERSION_CODES.Q) return false
        val renderer = glRenderer?.trim()?.lowercase().orEmpty()
        return "mali" in renderer
    }

    /**
     * 通过一次性 1x1 离屏 EGL Pbuffer 读取真实的 `GL_RENDERER` 字符串（如 `Mali-G76`、`Adreno (TM) 640`），
     * 并在退出前恢复调用线程原有的 EGL 上下文，避免靠机型或代号字符串猜 GPU。
     */
    internal fun queryGlRenderer(): String? = runCatching {
        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevContext = EGL14.eglGetCurrentContext()

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            return null
        }
        val config = configs[0] ?: return null

        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE,
        )
        val surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) return null

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroySurface(display, surface)
            return null
        }

        try {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null
            GLES20.glGetString(GLES20.GL_RENDERER)?.takeIf { it.isNotBlank() }
        } finally {
            if (prevDisplay != EGL14.EGL_NO_DISPLAY && prevContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevContext)
            } else {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
        }
    }.getOrNull()
}
