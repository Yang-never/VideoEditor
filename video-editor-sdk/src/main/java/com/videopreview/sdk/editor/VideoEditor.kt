package com.videopreview.sdk.editor

import com.videopreview.sdk.core.EditorCommand
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.ExportState
import com.videopreview.sdk.core.PlaybackState
import com.videopreview.sdk.core.PreviewHdrState
import com.videopreview.sdk.core.SpeedSegment
import com.videopreview.sdk.core.TimelineMapper
import com.videopreview.sdk.core.TimelineState
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.exporting.ExportConfig
import com.videopreview.sdk.exporting.ExportEngine
import com.videopreview.sdk.exporting.ExportEvent
import com.videopreview.sdk.exporting.ExportRequest
import com.videopreview.sdk.preview.PreviewEngine
import com.videopreview.sdk.preview.PreviewEvent
import com.videopreview.sdk.render.RenderEffect
import com.videopreview.sdk.thumbnail.ThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailFrame
import com.videopreview.sdk.thumbnail.ThumbnailRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 最终版 SDK 门面。
 *
 * MVI 保留：
 * - 单一 EditorState
 * - StateFlow 通知 UI
 * - 统一 EditorCommand 调度
 *
 * 去掉：
 * - EditorIntent
 * - EditorEffect
 * - reduce / Transition
 * - 命令队列 / 异步 Effect 转发
 *
 * 命令同步执行：先更新 State，再直接调用 Engine。
 * 只有导出编码本身是长任务，由 exportJob 承载；
 * 导出进度仍通过 StateFlow 回灌 UI。
 */
class VideoEditor(
    previewEngine: PreviewEngine? = null,
    exportEngine: ExportEngine? = null,
    thumbnailEngine: ThumbnailEngine? = null,
    initialState: EditorState = EditorState(),
) {

    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<EditorState> = mutableState.asStateFlow()

    private val mutableMessages = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
    )
    val messages: SharedFlow<String> = mutableMessages.asSharedFlow()

    private var previewEngine: PreviewEngine? = previewEngine
    private var exportEngine: ExportEngine? = exportEngine
    private var thumbnailEngine: ThumbnailEngine? = thumbnailEngine

    private val renderEffects = mutableListOf<RenderEffect>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var source: MediaSource? = null
    private var exportJob: Job? = null
    private var previewEventsJob: Job? = null

    init {
        bindPreview(previewEngine)
        applyRenderEffects()
        applyTimeline()
    }

    // ---------------------------------------------------------------------
    // Public command API
    // ---------------------------------------------------------------------

    fun play() {
        if (!state.value.playback.isPlaying) {
            dispatch(EditorCommand.TogglePlay)
        }
    }

    fun pause() {
        if (state.value.playback.isPlaying) {
            dispatch(EditorCommand.TogglePlay)
        }
    }

    fun togglePlay() = dispatch(EditorCommand.TogglePlay)

    fun toggleMute() = dispatch(EditorCommand.ToggleMute)

    fun toggleLooping() = dispatch(EditorCommand.ToggleLooping)

    fun seekTo(positionUs: Long, isFinal: Boolean) {
        dispatch(EditorCommand.SeekTo(positionUs, isFinal))
    }

    fun setTrim(range: TimeRange) {
        dispatch(EditorCommand.TrimChanged(range))
    }

    fun setTimeline(timeline: TimelineState) {
        dispatch(EditorCommand.TimelineChanged(timeline))
    }

    /** 源时间轴上添加一段慢动作/快放；endSpeed 与 speed 不同则为渐变曲线。 */
    fun addSpeedSegment(
        startUs: Long,
        endUs: Long,
        speed: Float,
        endSpeed: Float = speed,
    ) {
        val current = state.value
        val sourceDuration = current.timeline.sourceDurationUs
        if (sourceDuration <= 0L) {
            return
        }
        val segments = TimelineMapper.sanitize(
            sourceDuration,
            current.timeline.segments + SpeedSegment(startUs, endUs, speed, endSpeed)
        )
        dispatch(
            EditorCommand.TimelineChanged(
                current.timeline.copy(segments = segments)
            )
        )
    }

    fun clearSpeedSegments() {
        val current = state.value.timeline
        dispatch(EditorCommand.TimelineChanged(current.copy(segments = emptyList())))
    }

    fun setTargetFps(fps: Int) {
        val current = state.value.timeline
        dispatch(EditorCommand.TimelineChanged(current.copy(targetFps = fps.coerceIn(24, 60))))
    }

    fun setBitrate(bitrate: Int?) {
        val current = state.value.timeline
        dispatch(EditorCommand.TimelineChanged(current.copy(bitrate = bitrate)))
    }

    fun export() {
        dispatch(EditorCommand.ExportClicked)
    }

    fun attach(mediaSource: MediaSource) {
        source = mediaSource
        previewEngine?.attach(mediaSource)
        applyTimeline()
    }

    fun pausePreview() {
        previewEngine?.pause()
    }

    fun resumePreview() {
        previewEngine?.play()
    }

    // ---------------------------------------------------------------------
    // Unified synchronous dispatch
    // ---------------------------------------------------------------------

    @Synchronized
    fun dispatch(command: EditorCommand) {
        try {
            when (command) {
                is EditorCommand.MediaLoaded -> handleMediaLoaded(command)
                EditorCommand.TogglePlay -> handleTogglePlay()
                EditorCommand.ToggleMute -> handleToggleMute()
                EditorCommand.ToggleLooping -> handleToggleLooping()
                is EditorCommand.SeekTo -> handleSeekTo(command)
                is EditorCommand.ScrubTo -> handleScrubTo(command)
                is EditorCommand.PositionChanged -> {
                    update {
                        it.copy(
                            playback = it.playback.copy(
                                positionUs = command.positionUs
                                    .coerceIn(0L, it.durationUs),
                            )
                        )
                    }
                }

                is EditorCommand.PlaybackEnded -> {
                    update {
                        it.copy(
                            playback = it.playback.copy(
                                isPlaying = false,
                                isEnded = command.ended,
                                positionUs = if (command.ended) it.durationUs
                                else it.playback.positionUs,
                            )
                        )
                    }
                }

                is EditorCommand.PreviewHdrChanged -> {                    update {
                        it.copy(
                            previewHdr = PreviewHdrState(
                                enabled = command.enabled,
                                reason = command.reason,
                            )
                        )
                    }
                }

                is EditorCommand.TrimChanged -> {
                    update { it.copy(trim = command.range.clampTo(it.outputDurationUs)) }
                }

                is EditorCommand.TimelineChanged -> {
                    update {
                        val oldOutput = it.outputDurationUs
                        val timeline = command.timeline
                        val wasFull = it.trim.startUs <= 0L && it.trim.endUs >= oldOutput
                        val newTrim = if (wasFull) {
                            TimeRange.Full.clampTo(timeline.outputDurationUs)
                        } else {
                            it.trim.clampTo(timeline.outputDurationUs)
                        }
                        it.copy(timeline = timeline, trim = newTrim)
                    }
                    applyTimeline()
                }

                EditorCommand.ExportClicked -> handleExportClicked()
                is EditorCommand.ExportProgress -> {
                    update {
                        it.copy(
                            export = ExportState.Running(
                                command.percent.coerceIn(0, 100)
                            )
                        )
                    }
                }

                is EditorCommand.ExportSucceeded -> {
                    update {
                        it.copy(
                            export = ExportState.Success(
                                uri = command.uri,
                                displayPath = command.displayPath,
                                hdrPreserved = command.hdrPreserved,
                                hdrToneMappedToSdr = command.hdrToneMappedToSdr,
                            )
                        )
                    }
                    val hdrNote = when {
                        command.hdrPreserved -> "（HDR 已保留）"
                        command.hdrToneMappedToSdr -> "（HDR 已转为 SDR）"
                        else -> ""
                    }
                    postMessage("已导出到 ${command.displayPath}$hdrNote")
                }

                is EditorCommand.ExportFailed -> {
                    update {
                        it.copy(
                            export = ExportState.Failed(
                                command.message
                            )
                        )
                    }
                    postMessage(command.message)
                }

                is EditorCommand.Error -> {
                    update { it.copy(error = command.message) }
                    postMessage(command.message)
                }

                EditorCommand.ClearError -> update { it.copy(error = null) }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            reportError(error)
        }
    }

    private fun handleMediaLoaded(command: EditorCommand.MediaLoaded) {
        val duration = command.metadata.durationUs
        val isNewSource = state.value.source != command.source
        update {
            it.copy(
                source = command.source,
                metadata = command.metadata,
                playback = PlaybackState(
                    isLooping = it.playback.isLooping,
                ),
                trim = TimeRange.Full.clampTo(duration),
                timeline = TimelineState(sourceDurationUs = duration),
                export = ExportState.Idle,
                error = null,
            )
        }
        if (isNewSource) {
            applyTimeline()
        }
    }

    private fun handleTogglePlay() {
        val current = state.value
        if (current.metadata == null) {
            return
        }

        if (current.playback.isPlaying) {
            update {
                it.copy(playback = it.playback.copy(isPlaying = false))
            }
            previewEngine?.pause()
            return
        }

        val restart = current.playback.isEnded
        update {
            it.copy(
                playback = it.playback.copy(
                    isPlaying = true,
                    isEnded = false,
                    positionUs = if (restart) 0L else it.playback.positionUs,
                )
            )
        }

        if (restart) {
            previewEngine?.seekTo(0L)
        }
        previewEngine?.play()
    }

    private fun handleToggleMute() {
        val muted = !state.value.playback.isMuted
        update {
            it.copy(playback = it.playback.copy(isMuted = muted))
        }
        previewEngine?.setMuted(muted)
    }

    private fun handleToggleLooping() {
        val enabled = !state.value.playback.isLooping
        update {
            it.copy(playback = it.playback.copy(isLooping = enabled))
        }
        previewEngine?.setLooping(enabled)
    }

    private fun handleSeekTo(command: EditorCommand.SeekTo) {
        val current = state.value
        val position = command.positionUs.coerceIn(0L, current.durationUs)

        if (current.playback.isPlaying) {
            update {
                it.copy(playback = it.playback.copy(isPlaying = false))
            }
            previewEngine?.pause()
        }

        update {
            it.copy(
                playback = it.playback.copy(
                    positionUs = position,
                    isPlaying = false,
                    isEnded = false,
                )
            )
        }

        if (command.isFinal) {
            previewEngine?.seekTo(position)
        } else {
            previewEngine?.scrubTo(position)
        }
    }

    private fun handleScrubTo(command: EditorCommand.ScrubTo) {
        val position = command.positionUs.coerceIn(0L, state.value.durationUs)
        update {
            it.copy(playback = it.playback.copy(positionUs = position))
        }
        previewEngine?.scrubTo(position)
    }

    private fun handleExportClicked() {
        val current = state.value
        val mediaSource = current.source
        if (mediaSource == null ||
            current.metadata == null ||
            current.isBusyExporting
        ) {
            return
        }

        if (current.playback.isPlaying) {
            update {
                it.copy(playback = it.playback.copy(isPlaying = false))
            }
            previewEngine?.pause()
        }

        update {
            it.copy(
                export = ExportState.Preparing,
                error = null,
            )
        }

        startExport(mediaSource, current.trim, current.playback.isMuted)
    }

    private fun startExport(
        mediaSource: MediaSource,
        range: TimeRange,
        muted: Boolean,
    ) {
        val engine = exportEngine ?: return

        exportJob?.cancel()
        exportJob = scope.launch {
            try {
                engine.export(
                    ExportRequest(
                        source = mediaSource,
                        range = range,
                        config = ExportConfig(
                            muteAudio = muted,
                            timeline = state.value.timeline,
                        ),
                    )
                ).collect { event ->
                    when (event) {
                        ExportEvent.Preparing -> Unit
                        is ExportEvent.Progress -> {
                            dispatch(EditorCommand.ExportProgress(event.percent))
                        }

                        is ExportEvent.Success -> {
                            dispatch(
                                EditorCommand.ExportSucceeded(
                                    event.uri,
                                    event.displayPath,
                                    event.hdrPreserved,
                                    event.hdrToneMappedToSdr,
                                )
                            )
                        }

                        is ExportEvent.Failed -> {
                            dispatch(EditorCommand.ExportFailed(event.message))
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                dispatch(
                    EditorCommand.ExportFailed(
                        error.message ?: error.javaClass.simpleName
                    )
                )
            }
        }
    }

    // ---------------------------------------------------------------------
    // Components / events
    // ---------------------------------------------------------------------

    fun setRenderEffects(effects: List<RenderEffect>) {
        val previous = renderEffects.toList()
        renderEffects.clear()
        renderEffects.addAll(effects)
        previous.filter { old ->
            effects.none { new -> new === old }
        }.forEach { it.release() }
        applyRenderEffects()
    }

    suspend fun loadThumbnails(request: ThumbnailRequest): List<ThumbnailFrame> {
        return thumbnailEngine?.load(request) ?: emptyList()
    }

    fun cancelThumbnails() {
        thumbnailEngine?.cancel()
    }

    fun postMessage(message: String) {
        mutableMessages.tryEmit(message)
    }

    fun release() {
        previewEventsJob?.cancel()
        previewEventsJob = null
        exportJob?.cancel()
        exportJob = null
        renderEffects.forEach { it.release() }
        renderEffects.clear()
        previewEngine?.release()
        exportEngine?.cancel()
        scope.cancel()
    }

    private fun bindPreview(engine: PreviewEngine?) {
        previewEventsJob?.cancel()
        previewEngine = engine

        if (engine == null) {
            previewEventsJob = null
            return
        }

        previewEventsJob = scope.launch {
            try {
                engine.events.collect { event -> onPreviewEvent(event) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                reportError(error)
            }
        }

        source?.let { engine.attach(it) }
        applyRenderEffects()
        applyTimeline()
    }

    private fun applyTimeline() {
        previewEngine?.setTimeline(state.value.timeline)
    }

    private fun applyRenderEffects() {
        val snapshot = renderEffects.sortedBy { it.order }
        previewEngine?.setRenderEffects(snapshot)
        exportEngine?.setRenderEffects(snapshot)
    }

    private fun onPreviewEvent(event: PreviewEvent) {
        when (event) {
            is PreviewEvent.MetadataReady -> {
                source?.let { currentSource ->
                    dispatch(
                        EditorCommand.MediaLoaded(currentSource, event.metadata)
                    )
                }
            }

            is PreviewEvent.Position -> {
                dispatch(EditorCommand.PositionChanged(event.positionUs))
            }

            is PreviewEvent.Ended -> {
                dispatch(EditorCommand.PlaybackEnded(true))
            }

            is PreviewEvent.HdrPreviewMode -> {
                dispatch(EditorCommand.PreviewHdrChanged(event.enabled, event.reason))
            }

            is PreviewEvent.Error -> {
                dispatch(EditorCommand.Error(event.message))
            }

            is PreviewEvent.FirstFrame -> Unit
        }
    }

    private fun update(block: (EditorState) -> EditorState) {
        mutableState.update(block)
    }

    private fun reportError(error: Throwable) {
        val message = error.message ?: error.javaClass.simpleName
        update { it.copy(error = message) }
        postMessage(message)
    }
}