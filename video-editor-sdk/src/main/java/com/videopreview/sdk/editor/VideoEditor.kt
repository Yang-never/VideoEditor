package com.videopreview.sdk.editor

import com.videopreview.sdk.core.CompositionState
import com.videopreview.sdk.core.EditorCommand
import com.videopreview.sdk.core.EditorClip
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.ExportState
import com.videopreview.sdk.core.PlaybackState
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.exporting.CompositionExportEngine
import com.videopreview.sdk.exporting.CompositionExportRequest
import com.videopreview.sdk.exporting.ExportClip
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
    private val compositionExportEngine: CompositionExportEngine? = null,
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

    fun export() {
        dispatch(EditorCommand.ExportClicked)
    }

    fun loadComposition(clips: List<EditorClip>) {
        dispatch(EditorCommand.CompositionLoaded(clips))
    }

    fun selectClip(clipId: String) {
        dispatch(EditorCommand.SelectClip(clipId))
    }

    fun setClipTrim(clipId: String, range: TimeRange) {
        dispatch(EditorCommand.ClipTrimChanged(clipId, range))
    }

    fun compose() {
        dispatch(EditorCommand.ComposeClicked)
    }

    fun attach(mediaSource: MediaSource) {
        source = mediaSource
        previewEngine?.attach(mediaSource)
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
                is EditorCommand.CompositionLoaded -> handleCompositionLoaded(command)
                is EditorCommand.SelectClip -> handleSelectClip(command)
                is EditorCommand.ClipTrimChanged -> handleClipTrimChanged(command)
                EditorCommand.ComposeClicked -> handleComposeClicked()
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

                is EditorCommand.TrimChanged -> {
                    update { it.copy(trim = command.range.clampTo(it.durationUs)) }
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
                            )
                        )
                    }
                    postMessage("已导出到 ${command.displayPath}")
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
        val active = state.value.activeClip

        if (active != null) {
            update {
                val clips = it.composition.clips.map { clip ->
                    if (clip.id == active.id) {
                        clip.copy(metadata = command.metadata)
                    } else {
                        clip
                    }
                }
                it.copy(
                    source = command.source,
                    metadata = command.metadata,
                    playback = it.playback.copy(isEnded = false),
                    trim = active.trim.clampTo(duration),
                    composition = CompositionState(clips),
                )
            }
            return
        }

        update {
            it.copy(
                source = command.source,
                metadata = command.metadata,
                playback = PlaybackState(
                    isLooping = it.playback.isLooping,
                ),
                trim = TimeRange.Full.clampTo(duration),
                export = ExportState.Idle,
                error = null,
            )
        }
    }

    private fun handleCompositionLoaded(command: EditorCommand.CompositionLoaded) {
        val first = command.clips.firstOrNull() ?: return
        update {
            it.copy(
                composition = CompositionState(command.clips),
                activeClipId = first.id,
                source = first.source,
                metadata = first.metadata,
                playback = PlaybackState(
                    isLooping = it.playback.isLooping,
                ),
                trim = first.trim,
                export = ExportState.Idle,
                error = null,
            )
        }
        previewEngine?.attach(first.source)
    }

    private fun handleSelectClip(command: EditorCommand.SelectClip) {
        val clip = state.value.composition.clips
            .firstOrNull { it.id == command.clipId }
            ?: return

        if (state.value.playback.isPlaying) {
            previewEngine?.pause()
        }

        update {
            it.copy(
                activeClipId = clip.id,
                source = clip.source,
                metadata = clip.metadata,
                playback = it.playback.copy(
                    isPlaying = false,
                    isEnded = false,
                    positionUs = 0L,
                ),
                trim = clip.trim,
            )
        }
        previewEngine?.attach(clip.source)
    }

    private fun handleClipTrimChanged(command: EditorCommand.ClipTrimChanged) {
        val current = state.value
        if (current.composition.clips.none { it.id == command.clipId }) {
            return
        }

        update {
            val clips = it.composition.clips.map { clip ->
                if (clip.id == command.clipId) {
                    clip.copy(
                        trim = command.range.clampTo(clip.metadata.durationUs)
                    )
                } else {
                    clip
                }
            }
            val active = clips.firstOrNull { clip ->
                clip.id == it.activeClipId
            }
            it.copy(
                composition = CompositionState(clips),
                trim = if (active?.id == command.clipId) {
                    active.trim
                } else {
                    it.trim
                },
            )
        }
    }

    private fun handleComposeClicked() {
        val current = state.value
        if (current.composition.clips.isEmpty() ||
            current.isBusyExporting
        ) {
            return
        }
        if (compositionExportEngine == null) {
            reportError(IllegalStateException("未配置合成导出引擎"))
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

        startCompositionExport(current)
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
                        config = ExportConfig(muteAudio = muted),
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

    private fun startCompositionExport(current: EditorState) {
        val engine = compositionExportEngine ?: return
        val clips = current.composition.clips.map { clip ->
            ExportClip(
                source = clip.source,
                metadata = clip.metadata,
                range = clip.trim,
            )
        }

        exportJob?.cancel()
        exportJob = scope.launch {
            try {
                engine.export(
                    CompositionExportRequest(
                        clips = clips,
                        muteAudio = current.playback.isMuted,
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
        compositionExportEngine?.cancel()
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