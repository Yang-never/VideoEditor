package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorStateReduceTest {

    @Test
    fun toggleMuteUpdatesStateAndEmitsCommand() {
        val (state, effects) = reduce(EditorState(), EditorIntent.ToggleMute)

        assertTrue(state.playback.isMuted)
        assertEquals(listOf(EditorEffect.SetMuted(true)), effects)
    }

    @Test
    fun togglePlayWithoutMediaIsIgnored() {
        val (state, effects) = reduce(EditorState(), EditorIntent.TogglePlay)

        assertEquals(false, state.playback.isPlaying)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun positionChangedClampsToDuration() {
        val initial = EditorState(
            metadata = MediaMetadata(durationUs = 1_000_000L)
        )

        val (state, effects) = reduce(
            initial,
            EditorIntent.PositionChanged(2_000_000L),
        )

        assertEquals(1_000_000L, state.playback.positionUs)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun errorEmitsShowMessage() {
        val (state, effects) = reduce(
            EditorState(),
            EditorIntent.Error("boom"),
        )

        assertEquals("boom", state.error)
        assertEquals(listOf(EditorEffect.ShowMessage("boom")), effects)
    }

    @Test
    fun featureIntentDoesNotChangeCoreState() {
        val initial = EditorState()
        val (state, effects) = reduce(
            initial,
            EditorIntent.Feature("filter", "warm"),
        )

        assertEquals(initial, state)
        assertTrue(effects.isEmpty())
    }

    private fun reduce(
        state: EditorState,
        intent: EditorIntent,
    ): Pair<EditorState, List<EditorEffect>> {
        val effects = mutableListOf<EditorEffect>()
        val next = state.reduce(intent) { effects.add(it) }
        return next to effects
    }
}