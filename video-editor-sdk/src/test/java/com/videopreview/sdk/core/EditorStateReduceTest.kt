package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorStateReduceTest {

    @Test
    fun toggleMuteUpdatesStateAndEmitsCommand() {
        val result = EditorState().reduce(EditorIntent.ToggleMute)

        assertTrue(result.state.playback.isMuted)
        assertEquals(
            listOf(EditorEffect.SetMuted(true)),
            result.effects,
        )
    }

    @Test
    fun togglePlayWithoutMediaIsIgnored() {
        val result = EditorState().reduce(EditorIntent.TogglePlay)

        assertEquals(false, result.state.playback.isPlaying)
        assertTrue(result.effects.isEmpty())
    }

    @Test
    fun positionChangedClampsToDuration() {
        val state = EditorState(
            metadata = MediaMetadata(durationUs = 1_000_000L)
        )

        val result = state.reduce(EditorIntent.PositionChanged(2_000_000L))

        assertEquals(1_000_000L, result.state.playback.positionUs)
        assertTrue(result.effects.isEmpty())
    }

    @Test
    fun errorEmitsShowMessage() {
        val result = EditorState().reduce(EditorIntent.Error("boom"))

        assertEquals("boom", result.state.error)
        assertEquals(
            listOf(EditorEffect.ShowMessage("boom")),
            result.effects,
        )
    }

    @Test
    fun featureIntentDoesNotChangeCoreState() {
        val state = EditorState()
        val result = state.reduce(EditorIntent.Feature("filter", "warm"))

        assertEquals(state, result.state)
        assertTrue(result.effects.isEmpty())
    }
}