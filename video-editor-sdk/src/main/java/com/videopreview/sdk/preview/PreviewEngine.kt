package com.videopreview.sdk.preview

import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimelineState
import com.videopreview.sdk.render.RenderEffect
import kotlinx.coroutines.flow.Flow

sealed interface PreviewEvent {
    data class MetadataReady(val metadata: MediaMetadata) : PreviewEvent
    data class Position(val positionUs: Long) : PreviewEvent
    data class FirstFrame(val source: MediaSource) : PreviewEvent
    data class Ended(val source: MediaSource) : PreviewEvent
    data class Error(val message: String, val cause: Throwable? = null) : PreviewEvent

    /** 预览是否走 HDR 直通；reason 用于界面提示。 */
    data class HdrPreviewMode(val enabled: Boolean, val reason: String) : PreviewEvent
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

    /** 时间轴（速度段/目标帧率）；默认实现忽略。 */
    fun setTimeline(timeline: TimelineState) = Unit

    /** 预览和导出共用同一组渲染效果；默认实现忽略。 */
    fun setRenderEffects(effects: List<RenderEffect>) = Unit

    fun release()
}