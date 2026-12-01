package com.videopreview.sdk.exporting

import android.net.Uri
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.plugin.EditorCapability
import com.videopreview.sdk.plugin.EditorPlugin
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

/** 归一化裁剪矩形，0..1；null 表示完整画面。 */
data class CropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

data class ExportConfig(
    val videoCodec: VideoCodec = VideoCodec.H264,
    val encoderPreference: EncoderPreference = EncoderPreference.AUTO,
    val frameRate: Int? = null,
    val bitrate: Int? = null,
    val crop: CropRect? = null,
    val muteAudio: Boolean = false,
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

interface ExportEngine : EditorPlugin {
    override val capabilities: Set<EditorCapability>
        get() = setOf(EditorCapability.EXPORT)

    /** 与 PreviewEngine 共用同一组渲染效果；默认实现忽略。 */
    fun setRenderEffects(effects: List<RenderEffect>) = Unit

    fun export(request: ExportRequest): Flow<ExportEvent>
    fun cancel()
}