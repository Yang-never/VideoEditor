package com.videopreview.sdk.editor

import com.videopreview.sdk.core.EditorIntent
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.exporting.ExportEngine
import com.videopreview.sdk.exporting.ExportEvent
import com.videopreview.sdk.exporting.ExportRequest
import com.videopreview.sdk.plugin.EditorFeature
import com.videopreview.sdk.plugin.EditorHost
import com.videopreview.sdk.preview.PreviewEngine
import com.videopreview.sdk.preview.PreviewEvent
import com.videopreview.sdk.render.RenderEffect
import com.videopreview.sdk.render.RenderFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VideoEditorTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun toggleMuteUpdatesStateAndExecutesEffect() = runTest(dispatcher) {
        val preview = FakePreviewEngine()
        val editor = VideoEditor(
            previewEngine = preview,
            exportEngine = FakeExportEngine(),
            initialState = EditorState(
                metadata = MediaMetadata(durationUs = 1_000_000L),
            ),
        )

        editor.dispatch(EditorIntent.ToggleMute)
        advanceUntilIdle()

        assertTrue(editor.state.value.playback.isMuted)
        assertEquals(true, preview.muted)

        editor.release()
    }

    @Test
    fun togglePlayExecutesPreviewCommand() = runTest(dispatcher) {
        val preview = FakePreviewEngine()
        val editor = VideoEditor(
            previewEngine = preview,
            exportEngine = FakeExportEngine(),
            initialState = EditorState(
                metadata = MediaMetadata(durationUs = 1_000_000L),
            ),
        )

        editor.dispatch(EditorIntent.TogglePlay)
        advanceUntilIdle()

        assertTrue(editor.state.value.playback.isPlaying)
        assertEquals(true, preview.playing)

        editor.release()
    }

    @Test
    fun featureIntentIsRoutedBeforeReducer() = runTest(dispatcher) {
        val feature = FakeFeature()
        val editor = VideoEditor(
            previewEngine = FakePreviewEngine(),
            exportEngine = FakeExportEngine(),
        )

        editor.register(feature)
        editor.dispatch(EditorIntent.Feature("fake-feature", "payload"))
        advanceUntilIdle()

        assertTrue(feature.attached)
        assertTrue(feature.handled)
        assertEquals(EditorState(), editor.state.value)

        editor.release()
    }

    @Test
    fun registerReplacesPreviewEngineForSubsequentCommands() = runTest(dispatcher) {
        val first = FakePreviewEngine()
        val second = FakePreviewEngine()
        val editor = VideoEditor(
            previewEngine = first,
            exportEngine = FakeExportEngine(),
            initialState = EditorState(
                metadata = MediaMetadata(durationUs = 1_000_000L),
            ),
        )

        editor.register(second)
        editor.dispatch(EditorIntent.ToggleMute)
        advanceUntilIdle()

        assertEquals(true, second.muted)
        assertEquals(null, first.muted)

        editor.release()
    }

    @Test
    fun renderEffectIsSharedByPreviewAndExport() = runTest(dispatcher) {
        val preview = FakePreviewEngine()
        val export = FakeExportEngine()
        val editor = VideoEditor(
            previewEngine = preview,
            exportEngine = export,
        )

        val effect = FakeRenderEffect()
        editor.register(effect)
        advanceUntilIdle()

        assertEquals(listOf(effect), preview.renderEffects)
        assertEquals(listOf(effect), export.renderEffects)

        editor.unregister(effect.id)
        advanceUntilIdle()

        assertTrue(preview.renderEffects.isEmpty())
        assertTrue(export.renderEffects.isEmpty())
        assertTrue(effect.released)

        editor.release()
    }

    @Test
    fun renderEffectsAreOrderedByPriority() = runTest(dispatcher) {
        val preview = FakePreviewEngine()
        val export = FakeExportEngine()
        val editor = VideoEditor(
            previewEngine = preview,
            exportEngine = export,
        )

        val later = FakeRenderEffect(id = "later", order = 20)
        val earlier = FakeRenderEffect(id = "earlier", order = 10)

        editor.register(later)
        editor.register(earlier)
        advanceUntilIdle()

        assertEquals(listOf(earlier, later), preview.renderEffects)
        assertEquals(listOf(earlier, later), export.renderEffects)

        editor.release()
    }

    @Test
    fun commandFailureBecomesStateErrorAndQueueSurvives() = runTest(dispatcher) {
        val preview = FakePreviewEngine().apply { failOnMute = true }
        val editor = VideoEditor(
            previewEngine = preview,
            exportEngine = FakeExportEngine(),
            initialState = EditorState(
                metadata = MediaMetadata(durationUs = 1_000_000L),
            ),
        )

        editor.dispatch(EditorIntent.ToggleMute)
        advanceUntilIdle()

        assertTrue(editor.state.value.error != null)
        assertTrue(preview.muted == null)

        editor.dispatch(EditorIntent.TogglePlay)
        advanceUntilIdle()

        assertTrue(editor.state.value.playback.isPlaying)
        assertEquals(true, preview.playing)

        editor.release()
    }

    private class FakePreviewEngine : PreviewEngine {
        override val id: String = "fake-preview"
        private val mutableEvents = MutableSharedFlow<PreviewEvent>(extraBufferCapacity = 8)
        override val events: Flow<PreviewEvent> = mutableEvents

        var muted: Boolean? = null
        var playing: Boolean = false
        var failOnMute: Boolean = false
        val renderEffects = mutableListOf<RenderEffect>()

        override fun attach(source: com.videopreview.sdk.core.MediaSource) = Unit
        override fun play() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun seekTo(positionUs: Long) = Unit
        override fun scrubTo(positionUs: Long) = Unit
        override fun setMuted(muted: Boolean) {
            if (failOnMute) {
                error("mute failure")
            }
            this.muted = muted
        }

        override fun setLooping(enabled: Boolean) = Unit
        override fun setRenderEffects(effects: List<RenderEffect>) {
            renderEffects.clear()
            renderEffects.addAll(effects)
        }

        override fun release() = Unit
    }

    private class FakeExportEngine : ExportEngine {
        override val id: String = "fake-export"
        val renderEffects = mutableListOf<RenderEffect>()

        override fun setRenderEffects(effects: List<RenderEffect>) {
            renderEffects.clear()
            renderEffects.addAll(effects)
        }

        override fun export(request: ExportRequest): Flow<ExportEvent> = emptyFlow()
        override fun cancel() = Unit
    }

    private class FakeRenderEffect(
        override val id: String = "fake-render",
        override val order: Int = 0,
    ) : RenderEffect {
        var released = false

        override fun apply(frame: RenderFrame): RenderFrame = frame

        override fun release() {
            released = true
        }
    }

    private class FakeFeature : EditorFeature {
        override val id: String = "fake-feature"

        var attached = false
        var handled = false

        override fun attach(host: EditorHost) {
            attached = true
        }

        override fun handle(intent: EditorIntent.Feature): Boolean {
            handled = true
            return true
        }
    }
}