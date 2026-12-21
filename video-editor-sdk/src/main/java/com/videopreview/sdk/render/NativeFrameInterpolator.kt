package com.videopreview.sdk.render

import android.util.Log

/**
 * 光流插帧 SO（frameinterp）。
 *
 * 输入两张 RGBA8888 帧 + 时间 t，输出一张 RGBA8888 帧。
 * SO 不可用时返回 null，由调用方回退到 GL 帧混合。
 */
object NativeFrameInterpolator {

    private const val TAG = "NativeFrameInterpolator"

    val available: Boolean by lazy {
        try {
            System.loadLibrary("frameinterp")
            true
        } catch (error: Throwable) {
            Log.w(TAG, "光流 SO 加载失败，回退 GL 帧混合：${error.message}")
            false
        }
    }

    fun interpolate(
        frameA: ByteArray,
        frameB: ByteArray,
        width: Int,
        height: Int,
        time: Float,
    ): ByteArray? {
        if (!available || width <= 0 || height <= 0) {
            return null
        }
        return runCatching {
            nativeInterpolate(frameA, frameB, width, height, time)
        }.onFailure {
            Log.w(TAG, "光流插帧失败：${it.message}")
        }.getOrNull()
    }

    @JvmStatic
    private external fun nativeInterpolate(
        frameA: ByteArray,
        frameB: ByteArray,
        width: Int,
        height: Int,
        time: Float,
    ): ByteArray?
}
