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

    /**
     * 预览/导出变换矩阵：接入工程计算 content-relative NDC 矩阵，
     * SDK 只透传给 PreviewEngine 和导出路径。
     * 不写入 EditorState，避免每次手势都复制一份状态。
     */
    data class PreviewTransformChanged(val matrix: FloatArray?) : EditorCommand

    /** 只影响预览、不影响导出矩阵。 */
    data class PreviewOnlyTransformChanged(val matrix: FloatArray?) : EditorCommand

    /** 只更新导出矩阵；裁剪框选中的内容由接入工程生成。 */
    data class ExportTransformChanged(val matrix: FloatArray?) : EditorCommand

    data object ExportClicked : EditorCommand
    data class ExportProgress(val percent: Int) : EditorCommand
    data class ExportSucceeded(
        val uri: android.net.Uri,
        val displayPath: String,
    ) : EditorCommand

    data class ExportFailed(val message: String) : EditorCommand

    data class Error(val message: String) : EditorCommand
    data object ClearError : EditorCommand
}