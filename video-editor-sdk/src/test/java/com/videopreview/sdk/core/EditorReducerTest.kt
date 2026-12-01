package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorReducerTest {

    @Test
    fun toggleMuteUpdatesStateAndEmitsCommand() {
        val result = EditorReducer.reduce(EditorState(), EditorIntent.ToggleMute)

        assertTrue(result.state.playback.isMuted)
        assertEquals(
            listOf(EditorEffect.SetMuted(true)),
            result.effects,
        )
    }

    @Test
    fun togglePlayWithoutMediaIsIgnored() {
        val result = EditorReducer.reduce(EditorState(), EditorIntent.TogglePlay)

        assertEquals(false, result.state.playback.isPlaying)
        assertTrue(result.effects.isEmpty())
    }

    @Test
    fun positionChangedClampsToDuration() {
        val state = EditorState(
            metadata = MediaMetadata(durationUs = 1_000_000L)
        )

        val result = EditorReducer.reduce(
            state,
            EditorIntent.PositionChanged(2_000_000L),
        )

        assertEquals(1_000_000L, result.state.playback.positionUs)
        assertTrue(result.effects.isEmpty())
    }

    @Test
    fun errorEmitsShowMessage() {
        val result = EditorReducer.reduce(
            EditorState(),
            EditorIntent.Error("boom"),
        )

        assertEquals("boom", result.state.error)
        assertEquals(
            listOf(EditorEffect.ShowMessage("boom")),
            result.effects,
        )
    }

    @Test
    fun featureIntentDoesNotChangeCoreState() {
        val state = EditorState()
        val result = EditorReducer.reduce(
            state,
            EditorIntent.Feature("filter", "warm"),
        )

        assertEquals(state, result.state)
        assertTrue(result.effects.isEmpty())
    }
}