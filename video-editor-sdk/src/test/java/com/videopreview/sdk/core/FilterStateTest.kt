package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterStateTest {

    @Test
    fun toggleSelectsAndCancels() {
        val selected = FilterState.Empty.toggle(FilterId.CINEMATIC)
        assertTrue(selected.contains(FilterId.CINEMATIC))
        assertEquals("电影感", selected.summary)

        val canceled = selected.toggle(FilterId.CINEMATIC)
        assertFalse(canceled.isActive)
        assertEquals("", canceled.summary)
    }

    @Test
    fun selectingAnotherFilterReplacesPrevious() {
        val state = FilterState.Empty
            .toggle(FilterId.CINEMATIC)
            .toggle(FilterId.WARM)
        assertEquals(FilterId.WARM, state.selected?.id)
        assertEquals(1, state.layers.size)
        assertFalse(state.contains(FilterId.CINEMATIC))
    }

    @Test
    fun intensityIsClamped() {
        val state = FilterState.Empty
            .add(FilterId.MONO)
            .setIntensity(FilterId.MONO, 1.5f)
        assertEquals(1f, state.intensityOf(FilterId.MONO), 0.001f)

        val negative = state.setIntensity(FilterId.MONO, -1f)
        assertEquals(0f, negative.intensityOf(FilterId.MONO), 0.001f)
    }

    @Test
    fun onlyOneLayerIsKept() {
        val state = FilterState(
            listOf(
                FilterLayer(FilterId.CINEMATIC),
                FilterLayer(FilterId.WARM),
            )
        ).normalized()
        assertEquals(1, state.layers.size)
        assertEquals(FilterId.CINEMATIC, state.selected?.id)
    }
}
