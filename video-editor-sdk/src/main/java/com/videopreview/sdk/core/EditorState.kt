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
    val export: ExportState = ExportState.Idle,
    val error: String? = null,
) {
    val durationUs: Long get() = metadata?.durationUs ?: 0L
    val isBusyExporting: Boolean
        get() = export is ExportState.Preparing || export is ExportState.Running
}

/** 内部迁移结果：对外只暴露状态和命令回调。 */
private data class EditorTransition(
    val state: EditorState,
    val effects: List<EditorEffect> = emptyList(),
)

/**
 * 纯状态迁移入口。
 *
 * 状态更新和命令输出合并为一个调用：
 * 调用方拿新状态，命令通过 emitEffect 立即收集。
 */
fun EditorState.reduce(
    intent: EditorIntent,
    emitEffect: (EditorEffect) -> Unit,
): EditorState {
    val transition = reduceTransition(intent)
    transition.effects.forEach(emitEffect)
    return transition.state
}

/** 纯状态迁移：不访问 Android，不启动线程，不执行 I/O。 */
private fun EditorState.reduceTransition(intent: EditorIntent): EditorTransition {
    val state = this
        return when (intent) {
            is EditorIntent.MediaLoaded -> {
                val duration = intent.metadata.durationUs
                EditorTransition(
                    state = state.copy(
                        source = intent.source,
                        metadata = intent.metadata,
                        playback = PlaybackState(
                            isLooping = state.playback.isLooping,
                        ),
                        trim = TimeRange.Full.clampTo(duration),
                        export = ExportState.Idle,
                        error = null,
                    )
                )
            }

            EditorIntent.TogglePlay -> {
                if (state.metadata == null) {
                    return EditorTransition(state)
                }
                if (state.playback.isPlaying) {
                    EditorTransition(
                        state = state.copy(
                            playback = state.playback.copy(isPlaying = false),
                        ),
                        effects = listOf(EditorEffect.Pause),
                    )
                } else {
                    val restart = state.playback.isEnded
                    EditorTransition(
                        state = state.copy(
                            playback = state.playback.copy(
                                isPlaying = true,
                                isEnded = false,
                                positionUs = if (restart) 0L else state.playback.positionUs,
                            ),
                        ),
                        effects = buildList {
                            if (restart) add(EditorEffect.SeekTo(0L))
                            add(EditorEffect.Play)
                        },
                    )
                }
            }

            EditorIntent.ToggleMute -> {
                val muted = !state.playback.isMuted
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(isMuted = muted),
                    ),
                    effects = listOf(EditorEffect.SetMuted(muted)),
                )
            }

            EditorIntent.ToggleLooping -> {
                val enabled = !state.playback.isLooping
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(isLooping = enabled),
                    ),
                    effects = listOf(EditorEffect.SetLooping(enabled)),
                )
            }

            is EditorIntent.SeekTo -> {
                val position = intent.positionUs.coerceIn(0L, state.durationUs)
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(
                            positionUs = position,
                            isPlaying = false,
                            isEnded = false,
                        ),
                    ),
                    effects = buildList {
                        if (state.playback.isPlaying) {
                            add(EditorEffect.Pause)
                        }
                        add(
                            if (intent.isFinal) {
                                EditorEffect.SeekTo(position)
                            } else {
                                EditorEffect.ScrubTo(position)
                            }
                        )
                    },
                )
            }

            is EditorIntent.ScrubTo -> {
                val position = intent.positionUs.coerceIn(0L, state.durationUs)
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(positionUs = position),
                    ),
                    effects = listOf(EditorEffect.ScrubTo(position)),
                )
            }

            is EditorIntent.PositionChanged -> {
                val position = intent.positionUs.coerceIn(0L, state.durationUs)
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(positionUs = position),
                    )
                )
            }

            is EditorIntent.PlaybackEnded -> {
                EditorTransition(
                    state = state.copy(
                        playback = state.playback.copy(
                            isPlaying = false,
                            isEnded = intent.ended,
                            positionUs = if (intent.ended) state.durationUs
                            else state.playback.positionUs,
                        ),
                    )
                )
            }

            is EditorIntent.TrimChanged -> {
                val range = intent.range.clampTo(state.durationUs)
                EditorTransition(
                    state = state.copy(trim = range),
                )
            }

            EditorIntent.ExportClicked -> {
                val source = state.source
                if (source == null || state.metadata == null || state.isBusyExporting) {
                    EditorTransition(state)
                } else {
                    EditorTransition(
                        state = state.copy(
                            playback = state.playback.copy(isPlaying = false),
                            export = ExportState.Preparing,
                            error = null,
                        ),
                        effects = buildList {
                            if (state.playback.isPlaying) {
                                add(EditorEffect.Pause)
                            }
                            add(
                                EditorEffect.StartExport(
                                    source = source,
                                    trim = state.trim,
                                    muted = state.playback.isMuted,
                                )
                            )
                        },
                    )
                }
            }

            is EditorIntent.ExportProgress -> {
                EditorTransition(
                    state = state.copy(
                        export = ExportState.Running(intent.percent.coerceIn(0, 100)),
                    )
                )
            }

            is EditorIntent.ExportSucceeded -> {
                EditorTransition(
                    state = state.copy(
                        export = ExportState.Success(
                            uri = intent.uri,
                            displayPath = intent.displayPath,
                        ),
                    ),
                    effects = listOf(
                        EditorEffect.ShowMessage("已导出到 ${intent.displayPath}")
                    ),
                )
            }

            is EditorIntent.ExportFailed -> {
                EditorTransition(
                    state = state.copy(
                        export = ExportState.Failed(intent.message),
                    ),
                    effects = listOf(EditorEffect.ShowMessage(intent.message)),
                )
            }

            is EditorIntent.Error -> {
                EditorTransition(
                    state = state.copy(error = intent.message),
                    effects = listOf(EditorEffect.ShowMessage(intent.message)),
                )
            }

            EditorIntent.ClearError -> EditorTransition(state.copy(error = null))

            is EditorIntent.Feature -> EditorTransition(state)
        }
    }
