package com.videopreview.sdk.editor

import com.videopreview.sdk.capture.CaptureEngine
import com.videopreview.sdk.capture.CaptureRequest
import com.videopreview.sdk.capture.CaptureResult
import com.videopreview.sdk.core.EditorEffect
import com.videopreview.sdk.core.EditorIntent
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.reduce
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.exporting.ExportConfig
import com.videopreview.sdk.exporting.ExportEngine
import com.videopreview.sdk.exporting.ExportEvent
import com.videopreview.sdk.exporting.ExportRequest
import com.videopreview.sdk.plugin.EditorFeature
import com.videopreview.sdk.plugin.EditorHost
import com.videopreview.sdk.plugin.EditorPlugin
import com.videopreview.sdk.plugin.EditorPluginRegistry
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * SDK 唯一门面。
 *
 * 数据流：
 * Host/Activity
 *   -> dispatch(Intent)
 *   -> EditorState.reduce
 *   -> StateFlow + 内部命令队列
 *   -> Preview/Export Engine
 *   -> Engine Event
 *   -> dispatch(Intent)
 *
 * 不再有 EditorStore + VideoEditor 两层转发。
 */
class VideoEditor(
    override val plugins: EditorPluginRegistry = EditorPluginRegistry(),
    previewEngine: PreviewEngine? = null,
    exportEngine: ExportEngine? = null,
    thumbnailEngine: ThumbnailEngine? = null,
    initialState: EditorState = EditorState(),
) : EditorHost {

    private val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<EditorState> = mutableState.asStateFlow()

    private val mutableMessages = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
    )
    val messages: SharedFlow<String> = mutableMessages.asSharedFlow()

    private var previewEngine: PreviewEngine? =
        previewEngine ?: plugins.find(PreviewEngine::class.java)
    private var exportEngine: ExportEngine? =
        exportEngine ?: plugins.find(ExportEngine::class.java)
    private var thumbnailEngine: ThumbnailEngine? =
        thumbnailEngine ?: plugins.find(ThumbnailEngine::class.java)

    private val renderEffects = mutableListOf<RenderEffect>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commandQueue = Channel<EditorEffect>(Channel.UNLIMITED)

    private var source: MediaSource? = null
    private var exportJob: Job? = null
    private var previewEventsJob: Job? = null

    init {
        bindPreview(previewEngine)
        exportEngine?.let { plugins.register(it) }
        thumbnailEngine?.let { plugins.register(it) }

        // 允许宿主先往 registry 里放 Feature，再创建 VideoEditor。
        plugins.all(EditorFeature::class.java).forEach { it.attach(this) }
        renderEffects.addAll(plugins.all(RenderEffect::class.java))
        applyRenderEffects()

        scope.launch {
            for (effect in commandQueue) {
                try {
                    executeEffect(effect)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    dispatch(
                        EditorIntent.Error(
                            error.message ?: error.javaClass.simpleName
                        )
                    )
                }
            }
        }
    }

    private fun bindPreview(engine: PreviewEngine?) {
        previewEventsJob?.cancel()
        previewEngine = engine

        if (engine == null) {
            previewEventsJob = null
            return
        }

        plugins.register(engine)
        previewEventsJob = scope.launch {
            try {
                engine.events.collect { event -> onPreviewEvent(event) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                dispatch(
                    EditorIntent.Error(
                        error.message ?: error.javaClass.simpleName
                    )
                )
            }
        }

        source?.let { engine.attach(it) }
        applyRenderEffects()
    }

    /** 单入口：状态同步更新，命令异步串行执行。 */
    @Synchronized
    override fun dispatch(intent: EditorIntent) {
        if (intent is EditorIntent.Feature) {
            val feature = plugins.find(
                EditorFeature::class.java,
                intent.featureId,
            )
            if (feature?.handle(intent) == true) {
                return
            }
        }

        val effects = mutableListOf<EditorEffect>()
        val nextState = mutableState.value.reduce(intent) { effects.add(it) }
        mutableState.value = nextState

        effects.forEach { effect ->
            commandQueue.trySend(effect)
        }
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

    fun register(plugin: EditorPlugin) {
        plugins.register(plugin)

        when (plugin) {
            is PreviewEngine -> bindPreview(plugin)
            is ExportEngine -> exportEngine = plugin
            is ThumbnailEngine -> thumbnailEngine = plugin
            is RenderEffect -> {
                if (renderEffects.none { it.id == plugin.id }) {
                    renderEffects.add(plugin)
                }
            }
            is EditorFeature -> plugin.attach(this)
        }

        applyRenderEffects()
    }

    fun unregister(pluginId: String): EditorPlugin? {
        val plugin = plugins.unregister(pluginId)

        when (plugin) {
            is PreviewEngine -> {
                if (previewEngine === plugin) {
                    bindPreview(plugins.find(PreviewEngine::class.java))
                }
            }

            is ExportEngine -> {
                if (exportEngine === plugin) {
                    exportEngine = plugins.find(ExportEngine::class.java)
                }
            }

            is ThumbnailEngine -> {
                if (thumbnailEngine === plugin) {
                    thumbnailEngine = plugins.find(ThumbnailEngine::class.java)
                }
            }

            is EditorFeature -> plugin.detach()
        }

        if (plugin is RenderEffect) {
            renderEffects.removeAll { it.id == plugin.id }
            plugin.release()
        }

        applyRenderEffects()
        return plugin
    }

    suspend fun loadThumbnails(request: ThumbnailRequest): List<ThumbnailFrame> {
        return thumbnailEngine?.load(request) ?: emptyList()
    }

    fun cancelThumbnails() {
        thumbnailEngine?.cancel()
    }

    suspend fun capture(request: CaptureRequest): CaptureResult? {
        return plugins.find(CaptureEngine::class.java)?.capture(request)
    }

    fun cancelCapture() {
        plugins.find(CaptureEngine::class.java)?.cancel()
    }

    private fun applyRenderEffects() {
        val snapshot = renderEffects.sortedWith(
            compareBy({ it.order }, { it.id })
        )
        previewEngine?.setRenderEffects(snapshot)
        exportEngine?.setRenderEffects(snapshot)
    }

    override fun postMessage(message: String) {
        scope.launch {
            mutableMessages.emit(message)
        }
    }

    fun release() {
        previewEventsJob?.cancel()
        previewEventsJob = null
        exportJob?.cancel()
        exportJob = null
        commandQueue.close()
        plugins.all(EditorFeature::class.java).forEach { it.detach() }
        renderEffects.forEach { it.release() }
        renderEffects.clear()
        previewEngine?.release()
        exportEngine?.cancel()
        scope.cancel()
    }

    private fun onPreviewEvent(event: PreviewEvent) {
        when (event) {
            is PreviewEvent.MetadataReady -> {
                source?.let { currentSource ->
                    dispatch(
                        EditorIntent.MediaLoaded(currentSource, event.metadata)
                    )
                }
            }

            is PreviewEvent.Position -> {
                dispatch(EditorIntent.PositionChanged(event.positionUs))
            }

            is PreviewEvent.Ended -> {
                dispatch(EditorIntent.PlaybackEnded(true))
            }

            is PreviewEvent.Error -> {
                dispatch(EditorIntent.Error(event.message))
            }

            is PreviewEvent.FirstFrame -> Unit
        }
    }

    private suspend fun executeEffect(effect: EditorEffect) {
        when (effect) {
            EditorEffect.Play -> previewEngine?.play()
            EditorEffect.Pause -> previewEngine?.pause()
            is EditorEffect.SeekTo -> previewEngine?.seekTo(effect.positionUs)
            is EditorEffect.ScrubTo -> previewEngine?.scrubTo(effect.positionUs)
            is EditorEffect.SetMuted -> previewEngine?.setMuted(effect.muted)
            is EditorEffect.SetLooping -> previewEngine?.setLooping(effect.enabled)
            is EditorEffect.ShowMessage -> mutableMessages.emit(effect.message)
            is EditorEffect.StartExport -> startExport(effect)
        }
    }

    private fun startExport(effect: EditorEffect.StartExport) {
        val engine = exportEngine ?: return
        val mediaSource = source ?: return

        exportJob?.cancel()
        exportJob = scope.launch {
            try {
                engine.export(
                    ExportRequest(
                        source = mediaSource,
                        range = effect.trim,
                        config = ExportConfig(muteAudio = effect.muted),
                    )
                ).collect { event ->
                    when (event) {
                        ExportEvent.Preparing -> Unit
                        is ExportEvent.Progress -> {
                            dispatch(EditorIntent.ExportProgress(event.percent))
                        }

                        is ExportEvent.Success -> {
                            dispatch(
                                EditorIntent.ExportSucceeded(
                                    event.uri,
                                    event.displayPath,
                                )
                            )
                        }

                        is ExportEvent.Failed -> {
                            dispatch(EditorIntent.ExportFailed(event.message))
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                dispatch(
                    EditorIntent.ExportFailed(
                        error.message ?: error.javaClass.simpleName
                    )
                )
            }
        }
    }
}