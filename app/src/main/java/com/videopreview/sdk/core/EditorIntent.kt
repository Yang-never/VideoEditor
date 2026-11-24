package com.videopreview.sdk.core

/** 宿主/引擎发给 SDK 的唯一意图集合。 */
sealed interface EditorIntent {

    data class MediaLoaded(
        val source: MediaSource,
        val metadata: MediaMetadata,
    ) : EditorIntent

    data object TogglePlay : EditorIntent
    data object ToggleMute : EditorIntent
    data object ToggleLooping : EditorIntent

    data class SeekTo(val positionUs: Long, val isFinal: Boolean) : EditorIntent
    data class ScrubTo(val positionUs: Long) : EditorIntent
    data class PositionChanged(val positionUs: Long) : EditorIntent
    data class PlaybackEnded(val ended: Boolean) : EditorIntent

    data class TrimChanged(val range: TimeRange) : EditorIntent

    data object ExportClicked : EditorIntent
    data class ExportProgress(val percent: Int) : EditorIntent
    data class ExportSucceeded(
        val uri: android.net.Uri,
        val displayPath: String,
    ) : EditorIntent
    data class ExportFailed(val message: String) : EditorIntent

    data class Error(val message: String) : EditorIntent
    data object ClearError : EditorIntent
}

/** 由 VideoEditor 执行的副作用。 */
sealed interface EditorEffect {
    data object Play : EditorEffect
    data object Pause : EditorEffect
    data class SeekTo(val positionUs: Long) : EditorEffect
    data class ScrubTo(val positionUs: Long) : EditorEffect
    data class SetMuted(val muted: Boolean) : EditorEffect
    data class SetLooping(val enabled: Boolean) : EditorEffect
    data class StartExport(
        val source: MediaSource,
        val trim: TimeRange,
        val muted: Boolean,
    ) : EditorEffect
    data class ShowMessage(val message: String) : EditorEffect
}