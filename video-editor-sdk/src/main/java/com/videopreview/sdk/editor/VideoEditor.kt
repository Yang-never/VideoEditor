package com.videopreview.sdk.editor

import com.videopreview.sdk.core.EditorEffect
import com.videopreview.sdk.core.EditorIntent
import com.videopreview.sdk.core.EditorStore
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.exporting.ExportConfig
import com.videopreview.sdk.exporting.ExportEngine
import com.videopreview.sdk.exporting.ExportEvent
import com.videopreview.sdk.exporting.ExportRequest
import com.videopreview.sdk.plugin.EditorPlugin
import com.videopreview.sdk.plugin.EditorPluginRegistry
import com.videopreview.sdk.preview.PreviewEngine
import com.videopreview.sdk.preview.PreviewEvent
import com.videopreview.sdk.thumbnail.ThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailFrame
import com.videopreview.sdk.thumbnail.ThumbnailRequest
import com.videopreview.sdk.trim.DefaultTrimController
import com.videopreview.sdk.trim.TrimController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * SDK 门面：组合 MVI Store 与默认/自定义引擎。
 *
 * 宿主只需要：
 * - editor.attach(source)
 * - editor.dispatch(intent)
 * - collect(editor.store.state)
 * - collect(editor.messages)
 * - editor.pausePreview()/resumePreview()/release()
 */
class VideoEditor(
    val store: EditorStore = EditorStore(),
    val plugins: EditorPluginRegistry = EditorPluginRegistry(),
    private val previewEngine: PreviewEngine? = null,
    private val exportEngine: ExportEngine? = null,
    private val thumbnailEngine: ThumbnailEngine? = null,
    private val trimController: TrimController = DefaultTrimController(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = mutableMessages.asSharedFlow()

    private var source: MediaSource? = null

    init {
        previewEngine?.let { plugins.register(it) }
        exportEngine?.let { plugins.register(it) }
        thumbnailEngine?.let { plugins.register(it) }
        plugins.register(trimController)

        previewEngine?.events?.let { events ->
            scope.launch {
                events.collect { event ->
                    when (event) {
                        is PreviewEvent.MetadataReady -> {
                            val currentSource = source
                            if (currentSource != null) {
                                store.dispatch(
                                    EditorIntent.MediaLoaded(currentSource, event.metadata)
                                )
                            }
                        }

                        is PreviewEvent.Position -> {
                            store.dispatch(EditorIntent.PositionChanged(event.positionUs))
                        }

                        is PreviewEvent.Ended -> {
                            store.dispatch(EditorIntent.PlaybackEnded(true))
                        }

                        is PreviewEvent.Error -> {
                            store.dispatch(EditorIntent.Error(event.message))
                        }

                        is PreviewEvent.FirstFrame -> Unit
                    }
                }
            }
        }

        scope.launch {
            store.effects.collect { effect ->
                executeEffect(effect)
            }
        }
    }

    fun attach(mediaSource: MediaSource) {
        source = mediaSource
        previewEngine?.attach(mediaSource)
    }

    fun dispatch(intent: EditorIntent) {
        if (intent is EditorIntent.TrimChanged) {
            trimController.setRange(intent.range)
        }
        store.dispatch(intent)
    }

    fun pausePreview() {
        previewEngine?.pause()
    }

    fun resumePreview() {
        previewEngine?.play()
    }

    fun register(plugin: EditorPlugin) {
        plugins.register(plugin)
    }

    suspend fun loadThumbnails(request: ThumbnailRequest): List<ThumbnailFrame> {
        return thumbnailEngine?.load(request) ?: emptyList()
    }

    fun cancelThumbnails() {
        thumbnailEngine?.cancel()
    }

    fun unregister(pluginId: String): EditorPlugin? =
        plugins.unregister(pluginId)

    fun release() {
        previewEngine?.release()
        exportEngine?.cancel()
        scope.cancel()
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
            is EditorEffect.StartExport -> {
                val engine = exportEngine ?: return
                val mediaSource = source ?: return
                val request = ExportRequest(
                    source = mediaSource,
                    range = effect.trim,
                    config = ExportConfig(muteAudio = effect.muted),
                )
                engine.export(request).collect { event ->
                    when (event) {
                        ExportEvent.Preparing -> Unit
                        is ExportEvent.Progress -> {
                            store.dispatch(EditorIntent.ExportProgress(event.percent))
                        }

                        is ExportEvent.Success -> {
                            store.dispatch(
                                EditorIntent.ExportSucceeded(event.uri, event.displayPath)
                            )
                        }

                        is ExportEvent.Failed -> {
                            store.dispatch(EditorIntent.ExportFailed(event.message))
                        }
                    }
                }
            }
        }
    }
}