package com.videopreview.sdk.preview

import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.render.RenderEffect
import kotlinx.coroutines.flow.Flow

sealed interface PreviewEvent {
    data class MetadataReady(val metadata: MediaMetadata) : PreviewEvent
    data class Position(val positionUs: Long) : PreviewEvent
    data class FirstFrame(val source: MediaSource) : PreviewEvent
    data class Ended(val source: MediaSource) : PreviewEvent
    data class Error(val message: String, val cause: Throwable? = null) : PreviewEvent
}

/**
 * 预览/播放引擎。
 *
 * attach 后由实现方管理 Surface、解码、音频和主时钟；
 * SDK 上层只通过事件和命令交互。
 */
interface PreviewEngine {
    val events: Flow<PreviewEvent>
    fun attach(source: MediaSource)
    fun play()
    fun pause()
    fun seekTo(positionUs: Long)
    fun scrubTo(positionUs: Long)
    fun setMuted(muted: Boolean)
    fun setLooping(enabled: Boolean)

    /**
     * content-relative 4x4 变换矩阵（列主序，视频内容 NDC 空间）。
     * 变换由接入工程计算，SDK 只负责上传 uniform 和按视频宽高比 letterbox。
     * null 表示恢复 SDK 默认的完整居中显示。
     */
    fun setRotation(degrees: Int, scale: Float = 1f) = Unit

    fun setTransform(matrix: FloatArray?) = Unit

    /** 预览后置 NDC 变换（镜像/透视），不影响导出。 */
    fun setPostTransform(matrix: FloatArray?) = Unit

    /** 预览和导出共用同一组渲染效果；默认实现忽略。 */
    fun setRenderEffects(effects: List<RenderEffect>) = Unit

    fun release()
}