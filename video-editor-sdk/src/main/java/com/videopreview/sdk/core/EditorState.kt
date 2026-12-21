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

/** 导出状态机。 */
sealed interface ExportState {
    data object Idle : ExportState
    data object Preparing : ExportState
    data class Running(val percent: Int) : ExportState
    data class Success(
        val uri: Uri,
        val displayPath: String,
    ) : ExportState
    data class Failed(val message: String) : ExportState
}

/** 一条可合成片段。 */
data class EditorClip(
    val id: String,
    val source: MediaSource,
    val metadata: MediaMetadata,
    val trim: TimeRange,
) {
    val durationUs: Long get() = trim.durationUs
}

/** 合成工程；当前最多两个片段。 */
data class CompositionState(
    val clips: List<EditorClip> = emptyList(),
) {
    val durationUs: Long
        get() = clips.sumOf { it.durationUs }
}

/**
 * 编辑器唯一状态源。
 *
 * composition 保存全部 Clip；
 * source/metadata/trim 保留当前 active clip 的兼容字段。
 */
data class EditorState(
    val source: MediaSource? = null,
    val metadata: MediaMetadata? = null,
    val playback: PlaybackState = PlaybackState(),
    val trim: TimeRange = TimeRange.Full,
    val composition: CompositionState = CompositionState(),
    val activeClipId: String? = null,
    val export: ExportState = ExportState.Idle,
    val error: String? = null,
) {
    val activeClip: EditorClip?
        get() = composition.clips.firstOrNull { it.id == activeClipId }

    val durationUs: Long
        get() = activeClip?.metadata?.durationUs
            ?: metadata?.durationUs
            ?: 0L

    val compositionDurationUs: Long
        get() = composition.durationUs

    val isBusyExporting: Boolean
        get() = export is ExportState.Preparing || export is ExportState.Running
}
