package com.videopreview.sdk.capture

import android.graphics.Bitmap
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.plugin.EditorCapability
import com.videopreview.sdk.plugin.EditorPlugin

data class CaptureRequest(
    val source: MediaSource,
    val positionUs: Long,
    val width: Int = 0,
    val height: Int = 0,
)

data class CaptureResult(
    val bitmap: Bitmap,
)

/**
 * 截屏/帧导出扩展点。
 * 当前不实现具体截屏，只固定接口，后续可替换成 GL 读回、MediaMetadataRetriever 或 ImageReader。
 */
interface CaptureEngine : EditorPlugin {
    override val capabilities: Set<EditorCapability>
        get() = setOf(EditorCapability.CAPTURE)

    suspend fun capture(request: CaptureRequest): CaptureResult
    fun cancel()
}