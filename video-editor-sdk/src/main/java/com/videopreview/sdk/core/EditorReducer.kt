package com.videopreview.sdk.core

/** 纯函数 reducer：不访问 Android 资源、不启动线程、不执行 I/O。 */
object EditorReducer {

    data class Result(
        val state: EditorState,
        val effects: List<EditorEffect> = emptyList(),
    )

    fun reduce(state: EditorState, intent: EditorIntent): Result {
        return when (intent) {
            is EditorIntent.MediaLoaded -> {
                val duration = intent.metadata.durationUs
                Result(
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
                    return Result(state)
                }
                if (state.playback.isPlaying) {
                    Result(
                        state = state.copy(
                            playback = state.playback.copy(isPlaying = false),
                        ),
                        effects = listOf(EditorEffect.Pause),
                    )
                } else {
                    val restart = state.playback.isEnded
                    Result(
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
                Result(
                    state = state.copy(
                        playback = state.playback.copy(isMuted = muted),
                    ),
                    effects = listOf(EditorEffect.SetMuted(muted)),
                )
            }

            EditorIntent.ToggleLooping -> {
                val enabled = !state.playback.isLooping
                Result(
                    state = state.copy(
                        playback = state.playback.copy(isLooping = enabled),
                    ),
                    effects = listOf(EditorEffect.SetLooping(enabled)),
                )
            }

            is EditorIntent.SeekTo -> {
                val position = intent.positionUs.coerceIn(0L, state.durationUs)
                Result(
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
                Result(
                    state = state.copy(
                        playback = state.playback.copy(positionUs = position),
                    ),
                    effects = listOf(EditorEffect.ScrubTo(position)),
                )
            }

            is EditorIntent.PositionChanged -> {
                val position = intent.positionUs.coerceIn(0L, state.durationUs)
                Result(
                    state = state.copy(
                        playback = state.playback.copy(positionUs = position),
                    )
                )
            }

            is EditorIntent.PlaybackEnded -> {
                Result(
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
                Result(
                    state = state.copy(trim = range),
                )
            }

            EditorIntent.ExportClicked -> {
                val source = state.source
                if (source == null || state.metadata == null || state.isBusyExporting) {
                    Result(state)
                } else {
                    Result(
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
                Result(
                    state = state.copy(
                        export = ExportState.Running(intent.percent.coerceIn(0, 100)),
                    )
                )
            }

            is EditorIntent.ExportSucceeded -> {
                Result(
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
                Result(
                    state = state.copy(
                        export = ExportState.Failed(intent.message),
                    ),
                    effects = listOf(EditorEffect.ShowMessage(intent.message)),
                )
            }

            is EditorIntent.Error -> {
                Result(
                    state = state.copy(error = intent.message),
                    effects = listOf(EditorEffect.ShowMessage(intent.message)),
                )
            }

            EditorIntent.ClearError -> Result(state.copy(error = null))

            is EditorIntent.Feature -> Result(state)
        }
    }
}