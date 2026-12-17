package com.videopreview.sdk.filter

import com.videopreview.sdk.core.FilterId
import com.videopreview.sdk.core.FilterLayer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LutComposerTest {

    private fun invertLut(size: Int = 5): LutData {
        val values = FloatArray(size * size * size * 3)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val index = ((b * size + g) * size + r) * 3
                    values[index] = 1f - r / (size - 1f)
                    values[index + 1] = 1f - g / (size - 1f)
                    values[index + 2] = 1f - b / (size - 1f)
                }
            }
        }
        return LutData(size, values)
    }

    @Test
    fun identityKeepsColor() {
        val identity = LutComposer.identity()
        val sampled = LutComposer.sample(identity, 0.25f, 0.5f, 0.75f)
        assertArrayEquals(floatArrayOf(0.25f, 0.5f, 0.75f), sampled, 0.01f)
    }

    @Test
    fun invertLutFlipsChannels() {
        val sampled = LutComposer.sample(invertLut(), 0.25f, 0.5f, 0.75f)
        assertArrayEquals(floatArrayOf(0.75f, 0.5f, 0.25f), sampled, 0.02f)
    }

    @Test
    fun composeWithHalfIntensityBlends() {
        val provider = object : LutProvider {
            override fun get(id: FilterId): LutData = invertLut()
        }
        val result = LutComposer.compose(
            listOf(FilterLayer(FilterId.CINEMATIC, 0.5f)),
            provider,
        )
        val sampled = LutComposer.sample(result, 0.25f, 0.5f, 0.75f)
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f), sampled, 0.02f)
    }

    @Test
    fun emptyStackIsIdentity() {
        val provider = object : LutProvider {
            override fun get(id: FilterId): LutData = invertLut()
        }
        val result = LutComposer.compose(emptyList(), provider)
        val sampled = LutComposer.sample(result, 0.2f, 0.4f, 0.6f)
        assertEquals(0.2f, sampled[0], 0.01f)
        assertEquals(0.4f, sampled[1], 0.01f)
        assertEquals(0.6f, sampled[2], 0.01f)
    }
}
