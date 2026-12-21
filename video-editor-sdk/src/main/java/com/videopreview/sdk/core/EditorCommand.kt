package com.videopreview.sdk.core

/**
 * SDK 统一指令。
 *
 * 所有核心指令由 VideoEditor 同步调度：
 * 先更新 EditorState，再直接调用对应 Engine。
 * 不再经过 EditorEffect / CommandQueue / EditorReducer。
 */
sealed interface EditorCommand {

    data class MediaLoaded(
        val source: MediaSource,
        val metadata: MediaMetadata,
    ) : EditorCommand

    data object TogglePlay : EditorCommand
    data object ToggleMute : EditorCommand
    data object ToggleLooping : EditorCommand

    data class SeekTo(
        val positionUs: Long,
        val isFinal: Boolean,
    ) : EditorCommand

    data class ScrubTo(val positionUs: Long) : EditorCommand
    data class PositionChanged(val positionUs: Long) : EditorCommand
    data class PlaybackEnded(val ended: Boolean) : EditorCommand

    data class TrimChanged(val range: TimeRange) : EditorCommand

    /** 调节参数变化（可叠加）。 */
    data class AdjustmentsChanged(val state: AdjustState) : EditorCommand
    data object ResetAdjustments : EditorCommand

    /** 预览 HDR 直通状态变化。 */
    data class PreviewHdrChanged(val enabled: Boolean, val reason: String) : EditorCommand

    data object ExportClicked : EditorCommand
    data class ExportProgress(val percent: Int) : EditorCommand
    data class ExportSucceeded(
        val uri: android.net.Uri,
        val displayPath: String,
        val hdrPreserved: Boolean = false,
        val hdrToneMappedToSdr: Boolean = false,
    ) : EditorCommand

    data class ExportFailed(val message: String) : EditorCommand

    data class Error(val message: String) : EditorCommand
    data object ClearError : EditorCommand
}