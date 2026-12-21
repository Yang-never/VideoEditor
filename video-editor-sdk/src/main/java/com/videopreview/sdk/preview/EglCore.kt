package com.videopreview.sdk.preview

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * EGL 的最小封装。
 *
 * 只做三件事：
 * 1. 建一个 OpenGL ES 3.0 的 display / config / context；
 * 2. 建一个 1×1 的 pbuffer，保证没有预览窗口时也有 current 的绘制目标；
 * 3. 需要时把 SurfaceView 的 Surface 包装成窗口 EGLSurface。
 *
 * 版本策略：
 * - 固定使用 ES3 上下文；
 * - shader 使用 `#version 300 es` 和 `GL_OES_EGL_image_external_essl3`；
 * - 创建失败会抛出可读异常，由 PreviewPipeline 显示到界面。
 *
 * 线程约束：
 * EGLContext 和创建它的线程绑定。本类的所有方法都必须在渲染线程调用。
 */
class EglCore(private val preferTenBit: Boolean = false) {

    companion object {
        private const val TAG = "EglCore"

        /** EGL_KHR_create_context 定义的 ES3 位，EGL14 常量表里没有，必须手写 */
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x40

        /** EGL_KHR_gl_colorspace / EGL_EXT_gl_colorspace_bt2020_hlg 的 token */
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
    }

    /** 当前 config 是否 10bit；HDR 导出必须为 true 才写 HLG。 */
    var isTenBit: Boolean = false
        private set

    /** 当前 EGL display 是否支持 BT.2020 HLG 窗口色彩空间。 */
    var supportsBt2020Hlg: Boolean = false
        private set

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay 失败" }

        val eglVersion = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, eglVersion, 0, eglVersion, 1)) {
            "eglInitialize 失败"
        }
        EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API)

        val extensions = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS).orEmpty()
        supportsBt2020Hlg = extensions.contains("EGL_EXT_gl_colorspace_bt2020_hlg")
        Log.i(TAG, "EGL 扩展：bt2020_hlg=$supportsBt2020Hlg")

        val config = chooseConfig(preferTenBit) ?: chooseConfig(false)
            ?: error("eglChooseConfig 没有可用配置")
        eglConfig = config

        isTenBit = configColorBits(config, EGL14.EGL_RED_SIZE) >= 10 &&
            configColorBits(config, EGL14.EGL_GREEN_SIZE) >= 10 &&
            configColorBits(config, EGL14.EGL_BLUE_SIZE) >= 10

        val contextAttributes = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            config,
            EGL14.EGL_NO_CONTEXT,
            contextAttributes,
            0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext 失败" }

        val pbufferAttributes = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        pbufferSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            config,
            pbufferAttributes,
            0
        )
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreatePbufferSurface 失败"
        }

        Log.i(
            TAG,
            "EGL 初始化完成：ES3，10bit=$isTenBit，config=$config，" +
                "RGBA=${configColorBits(config, EGL14.EGL_RED_SIZE)}/" +
                "${configColorBits(config, EGL14.EGL_GREEN_SIZE)}/" +
                "${configColorBits(config, EGL14.EGL_BLUE_SIZE)}/" +
                "${configColorBits(config, EGL14.EGL_ALPHA_SIZE)}"
        )
    }

    private fun chooseConfig(tenBit: Boolean): EGLConfig? {
        val colorBits = if (tenBit) intArrayOf(10, 10, 10, 2) else intArrayOf(8, 8, 8, 8)
        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, colorBits[0],
            EGL14.EGL_GREEN_SIZE, colorBits[1],
            EGL14.EGL_BLUE_SIZE, colorBits[2],
            EGL14.EGL_ALPHA_SIZE, colorBits[3],
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            // 同一个 config 既要能建窗口面，也要能建 1×1 pbuffer
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val chosen = EGL14.eglChooseConfig(
            eglDisplay,
            configAttributes,
            0,
            configs,
            0,
            configs.size,
            configCount,
            0
        )
        if (!chosen || configCount[0] <= 0) {
            return null
        }
        return configs[0]
    }

    private fun configColorBits(config: EGLConfig, attribute: Int): Int {
        val value = IntArray(1)
        return if (EGL14.eglGetConfigAttrib(eglDisplay, config, attribute, value, 0)) {
            value[0]
        } else {
            0
        }
    }

    /** 把唯一的 EGLContext 绑定到当前线程，并指定绘制/读取目标。 */
    fun makeCurrent(eglSurface: EGLSurface) {
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "makeCurrent 收到空 surface" }
        val success = EGL14.eglMakeCurrent(
            eglDisplay,
            eglSurface,
            eglSurface,
            eglContext
        )
        if (!success) {
            val eglError = EGL14.eglGetError()
            Log.e(TAG, "eglMakeCurrent 失败，eglError=0x${Integer.toHexString(eglError)}")
        }
        currentSurface = eglSurface
    }

    /** 没有窗口面时，切回 1×1 pbuffer，保证上下文仍然有效。 */
    fun makeCurrentOffscreen() {
        makeCurrent(pbufferSurface)
    }

    /** 把 SurfaceView 的 Surface 包装成窗口 EGLSurface。 */
    fun createWindowSurface(androidSurface: Surface): EGLSurface =
        createWindowSurface(androidSurface, bt2020Hlg = false)

    /**
     * @param bt2020Hlg true 时给窗口面声明 BT.2020 + HLG 色彩空间；
     *        仅在 EGL 扩展支持时生效，否则退回普通 SDR 窗口面。
     */
    fun createWindowSurface(androidSurface: Surface, bt2020Hlg: Boolean): EGLSurface {
        val config = eglConfig ?: error("EGLConfig 已释放")
        val attributes = if (bt2020Hlg && supportsBt2020Hlg) {
            intArrayOf(
                EGL_GL_COLORSPACE_KHR,
                EGL_GL_COLORSPACE_BT2020_HLG_EXT,
                EGL14.EGL_NONE,
            )
        } else {
            intArrayOf(EGL14.EGL_NONE)
        }
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            config,
            androidSurface,
            attributes,
            0
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            val eglError = EGL14.eglGetError()
            throw RuntimeException(
                "eglCreateWindowSurface 失败，bt2020Hlg=$bt2020Hlg，" +
                    "eglError=0x${Integer.toHexString(eglError)}"
            )
        }
        return eglSurface
    }

    fun querySurfaceWidth(eglSurface: EGLSurface): Int {
        return querySurface(eglSurface, EGL14.EGL_WIDTH)
    }

    fun querySurfaceHeight(eglSurface: EGLSurface): Int {
        return querySurface(eglSurface, EGL14.EGL_HEIGHT)
    }

    private fun querySurface(eglSurface: EGLSurface, attribute: Int): Int {
        val value = IntArray(1)
        return if (EGL14.eglQuerySurface(eglDisplay, eglSurface, attribute, value, 0)) {
            value[0]
        } else {
            0
        }
    }

    /** 给当前帧打显示时间戳，SurfaceFlinger 按这个时间做帧调度。 */
    fun setPresentationTime(nanoseconds: Long) {
        if (currentSurface != EGL14.EGL_NO_SURFACE) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, currentSurface, nanoseconds)
        }
    }

    /** 提交当前帧：把 back buffer 交给 SurfaceFlinger。 */
    fun swapBuffers(): Boolean {
        val success = EGL14.eglSwapBuffers(eglDisplay, currentSurface)
        if (!success) {
            val eglError = EGL14.eglGetError()
            Log.w(TAG, "eglSwapBuffers 失败，eglError=0x${Integer.toHexString(eglError)}")
        }
        return success
    }

    /** 销毁一个窗口面。调用前必须先切回 pbuffer。 */
    fun releaseSurface(eglSurface: EGLSurface?) {
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            return
        }
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        if (currentSurface == eglSurface) {
            currentSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /** 释放整个 EGL：先解除 current，再销毁 pbuffer / context / display。 */
    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglConfig = null
        currentSurface = EGL14.EGL_NO_SURFACE
        Log.i(TAG, "EGL 已释放")
    }
}