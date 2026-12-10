package com.videopreview.sdk.exporting

import android.net.Uri
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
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
    /** content-relative NDC 变换矩阵；null 表示使用原始完整画面。 */
    val transform: FloatArray? = null,
    /** 导出画幅宽高比；null 表示沿用源视频显示比例。 */
    val outputAspect: Float? = null,
    /** 导出像素尺寸；同时提供时优先于 outputAspect 推导的尺寸。 */
    val outputWidth: Int? = null,
    val outputHeight: Int? = null,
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
    ) : ExportEvent
    data class Failed(val message: String, val cause: Throwable? = null) : ExportEvent
}

interface ExportEngine {
    /** 与 PreviewEngine 共用同一组渲染效果；默认实现忽略。 */
    fun setRenderEffects(effects: List<RenderEffect>) = Unit

    fun export(request: ExportRequest): Flow<ExportEvent>
    fun cancel()
}