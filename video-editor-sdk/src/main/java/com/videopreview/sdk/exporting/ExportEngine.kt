package com.videopreview.sdk.exporting

import android.net.Uri
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.core.TimelineState
import com.videopreview.sdk.render.RenderEffect
import kotlinx.coroutines.flow.Flow

enum class VideoCodec {
    H264,
    H265,
}

enum class EncoderPreference {
    AUTO,
    HARDWARE,
    SOFTWARE,
}

data class ExportConfig(
    val videoCodec: VideoCodec = VideoCodec.H264,
    val encoderPreference: EncoderPreference = EncoderPreference.AUTO,
    val frameRate: Int? = null,
    val bitrate: Int? = null,
    val muteAudio: Boolean = false,
    /** 时间轴：速度段、目标帧率、码率。 */
    val timeline: TimelineState = TimelineState(),
)

data class ExportRequest(
    val source: MediaSource,
    val range: TimeRange,
    val config: ExportConfig = ExportConfig(),
)

sealed interface ExportEvent {
    data object Preparing : ExportEvent
    data class Progress(val percent: Int) : ExportEvent
    data class Success(
        val uri: Uri,
        val displayPath: String,
        val hdrPreserved: Boolean = false,
        val hdrToneMappedToSdr: Boolean = false,
    ) : ExportEvent
    data class Failed(val message: String, val cause: Throwable? = null) : ExportEvent
}

interface ExportEngine {
    /** 与 PreviewEngine 共用同一组渲染效果；默认实现忽略。 */
    fun setRenderEffects(effects: List<RenderEffect>) = Unit

    fun export(request: ExportRequest): Flow<ExportEvent>
    fun cancel()
}