package com.videopreview.sdk.exporting

import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import kotlinx.coroutines.flow.Flow

data class ExportClip(
    val source: MediaSource,
    val metadata: MediaMetadata,
    val range: TimeRange,
)

data class CompositionOutputSpec(
    val width: Int,
    val height: Int,
    val frameRate: Int = 30,
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
)

data class CompositionExportRequest(
    val clips: List<ExportClip>,
    val muteAudio: Boolean = false,
    val output: CompositionOutputSpec? = null,
)

/** 多 Clip 合成导出端口；与单 Clip ExportEngine 分开，避免污染现有接口。 */
interface CompositionExportEngine {
    fun export(request: CompositionExportRequest): Flow<ExportEvent>
    fun cancel()
}