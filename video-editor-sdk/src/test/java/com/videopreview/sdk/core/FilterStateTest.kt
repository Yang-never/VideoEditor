package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterStateTest {

    @Test
    fun toggleAddsAndRemoves() {
        val state = FilterState.Empty
            .toggle(FilterId.CINEMATIC)
            .toggle(FilterId.WARM)
        assertEquals(listOf(FilterId.CINEMATIC, FilterId.WARM), state.layers.map { it.id })
        assertTrue(state.contains(FilterId.CINEMATIC))

        val removed = state.toggle(FilterId.CINEMATIC)
        assertEquals(listOf(FilterId.WARM), removed.layers.map { it.id })
        assertFalse(removed.contains(FilterId.CINEMATIC))
    }

    @Test
    fun maxLayersIsFour() {
        var state = FilterState.Empty
        FilterState.All.take(5).forEach { state = state.add(it) }
        assertEquals(FilterState.MAX_LAYERS, state.layers.size)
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
    fun summaryKeepsOrder() {
        val state = FilterState.Empty
            .add(FilterId.CINEMATIC)
            .add(FilterId.VINTAGE)
        assertEquals("电影感 + 复古", state.summary)
    }
}
