package com.videopreview.sdk.core

import android.net.Uri

/** 播放状态，只保存 UI 需要的字段。 */
data class PlaybackState(
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val isLooping: Boolean = true,
    val positionUs: Long = 0L,
    val isEnded: Boolean = false,
)

/** 预览 HDR 模式；reason 用于界面提示。 */
data class PreviewHdrState(
    val enabled: Boolean = false,
    val reason: String = "",
)

/** 导出状态机。 */
sealed interface ExportState {
    data object Idle : ExportState
    data object Preparing : ExportState
    data class Running(val percent: Int) : ExportState
    data class Success(
        val uri: Uri,
        val displayPath: String,
        /** 导出结果是否仍是 HDR（HLG）。 */
        val hdrPreserved: Boolean = false,
        /** 是否因为设备能力/用户选择降成了 SDR。 */
        val hdrToneMappedToSdr: Boolean = false,
    ) : ExportState
    data class Failed(val message: String) : ExportState
}

/**
 * 编辑器唯一状态源。
 *
 * 所有 UI 字段都从这里派生，Activity 不再自己维护
 * isPlaying / isMuted / isExporting / trimStart / trimEnd。
 */
data class EditorState(
    val source: MediaSource? = null,
    val metadata: MediaMetadata? = null,
    val playback: PlaybackState = PlaybackState(),
    val trim: TimeRange = TimeRange.Full,
    /** 单 Clip 时间轴：速度段、输出帧率、码率。 */
    val timeline: TimelineState = TimelineState(),
    /** 当前预览是否 HDR 直通。 */
    val previewHdr: PreviewHdrState = PreviewHdrState(),
    val export: ExportState = ExportState.Idle,
    val error: String? = null,
) {
    val durationUs: Long get() = metadata?.durationUs ?: 0L
    /** 输出时间轴时长：速度段会改变总时长。 */
    val outputDurationUs: Long get() = timeline.outputDurationUs
    val isBusyExporting: Boolean
        get() = export is ExportState.Preparing || export is ExportState.Running
}
