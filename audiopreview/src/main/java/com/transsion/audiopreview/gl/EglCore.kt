package com.transsion.audiopreview.gl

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
class EglCore {

    companion object {
        private const val TAG = "EglCore"

        /** EGL_KHR_create_context 定义的 ES3 位，EGL14 常量表里没有，必须手写 */
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x40
    }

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

        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            // 同一个 config 既要能建窗口面，也要能建 1×1 pbuffer
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val configChosen = EGL14.eglChooseConfig(
            eglDisplay,
            configAttributes,
            0,
            configs,
            0,
            configs.size,
            configCount,
            0
        )
        check(configChosen && configCount[0] > 0) { "eglChooseConfig 失败" }
        val config = configs[0] ?: error("eglChooseConfig 没有返回可用配置")
        eglConfig = config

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

        Log.i(TAG, "EGL 初始化完成：ES3，config=$config")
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
    fun createWindowSurface(androidSurface: Surface): EGLSurface {
        val config = eglConfig ?: error("EGLConfig 已释放")
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            config,
            androidSurface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            val eglError = EGL14.eglGetError()
            throw RuntimeException(
                "eglCreateWindowSurface 失败，eglError=0x${Integer.toHexString(eglError)}"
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